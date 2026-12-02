/*
 * Local test harness for the CPI Groovy scripts (no SAP runtime needed).
 * Run from the repository root:
 *   groovy -cp btp-cpi/tests/stubs btp-cpi/tests/RunTests.groovy <output-dir>
 * Generated events are written to <output-dir> so tools/validate.sh can check them
 * against the JSON schemas in contracts/.
 */
import com.sap.gateway.ip.core.customdev.util.Message
import com.sap.it.api.ITApiFactory
import com.sap.it.api.mapping.ValueMappingApi
import groovy.json.JsonOutput
import groovy.json.JsonSlurper

File root = new File('btp-cpi')
File outDir = new File(args ? args[0] : 'build/test-output')
outDir.mkdirs()

def shell = new GroovyShell(this.class.classLoader)
def load = { String name -> shell.parse(new File(root, "scripts/${name}.groovy")) }
def fixture = { String name -> new File(root, "tests/fixtures/${name}").getText('UTF-8') }
def json = { String text -> new JsonSlurper().parseText(text) }

Map vmTable = json(fixture('value-mappings.json'))
def vmApi = [getMappedValue: { String sa, String sid, String sv, String ta, String tid -> vmTable["${sid}|${ta}|${sv}".toString()] }] as ValueMappingApi
ITApiFactory.register(ValueMappingApi, vmApi)
Closure<String> lookup = { String id, String agency, String value -> vmTable["${id}|${agency}|${value}".toString()] }

int passed = 0
List<String> failures = []
def test = { String name, Closure body ->
    try { body(); passed++; println "  PASS  ${name}" }
    catch (Throwable t) { failures << name; println "  FAIL  ${name}\n        ${t.class.simpleName}: ${t.message}" }
}
def expectThrows = { String fragment, Closure body ->
    try { body() } catch (Throwable t) {
        assert t.message?.contains(fragment): "Expected message containing '${fragment}' but got '${t.message}'"
        return
    }
    assert false: "Expected an exception containing '${fragment}'"
}
def ivaluaBase = { json(fixture('ivalua-supplier-approved.json')) }

// ------------------------------------------------------------------------------------------------
println 'IvaluaSupplierToCanonical'
def toCanonical = load('IvaluaSupplierToCanonical')

test('approved supplier is mapped through the CPI Message API') {
    def msg = new Message()
    msg.setBody(fixture('ivalua-supplier-approved.json'))
    toCanonical.processData(msg)
    assert msg.getProperty('SkipPublish') == 'false'
    assert msg.getHeaders().targetSystems == ',ECC,D365FO,'
    assert msg.getHeaders().SB_MessageId == 'SUP0001234-v7'
    assert msg.getProperty('BankAccountsWithheld') == 'NEW1'
    new File(outDir, 'supplier-changed.json').text = msg.getBody(String)

    def e = json(msg.getBody(String))
    assert e.data.changeType == 'Updated'
    assert e.data.addresses[0].country == 'NL'
    assert e.data.bankAccounts*.bankAccountId == ['MAIN']
    assert e.data.bankAccounts[0].iban == 'NL91ABNA0417164300'
    assert e.data.bankAccounts[0].swift == 'ABNANL2A'
    def ecc = e.data.targets.findAll { it.system == 'ECC' }
    assert ecc*.companyCode == ['1000', '2000']
    assert ecc*.erpVendorId == ['SUP0001234', 'SUP0001234']   // LIFNR is client-wide
    assert ecc*.paymentTerms == ['ZB30', 'ZB60']
    assert ecc[0].accountGroup == 'KRED' && ecc[0].reconciliationAccount == '160000' && ecc[0].language == 'N'
    def d365 = e.data.targets.find { it.system == 'D365FO' }
    assert d365.countryRegionId == 'NLD' && d365.vendorGroup == '10' && d365.erpVendorId == 'V-000871'
}

test('supplier without ERP references is a Created event with null erpVendorId') {
    def s = ivaluaBase(); s.erp_references = []
    def e = toCanonical.buildCanonical(s, lookup).event
    assert e.data.changeType == 'Created'
    assert e.data.targets.every { it.containsKey('erpVendorId') && it.erpVendorId == null }
    new File(outDir, 'supplier-changed-created.json').text = JsonOutput.toJson(e)
}

test('pending supplier is not published') {
    def s = ivaluaBase(); s.sup_status = 'PENDING_APPROVAL'
    assert toCanonical.buildCanonical(s, lookup).skip.contains('not publishable')
}

test('blocked supplier and unblock are detected') {
    def s = ivaluaBase(); s.sup_status = 'BLOCKED'
    assert toCanonical.buildCanonical(s, lookup).event.data.changeType == 'Blocked'
    s.sup_status = 'APPROVED'; s.previous_status = 'BLOCKED'
    assert toCanonical.buildCanonical(s, lookup).event.data.changeType == 'Unblocked'
}

test('sole proprietor is flagged as personal data') {
    def s = ivaluaBase(); s.legal_type = 'SOLE_PROPRIETOR'; s.first_name = 'Jan'; s.last_name = 'Jansen'
    def d = toCanonical.buildCanonical(s, lookup).event.data
    assert d.partyType == 'Person' && d.containsPersonalData && d.person.lastName == 'Jansen'
}

test('missing value mapping is rejected (nothing half-mapped is published)') {
    def s = ivaluaBase(); s.organizations[2].payment_terms = 'NET45'
    expectThrows('No value mapping Ivalua/PaymentTerms=\'NET45\' -> D365FO') { toCanonical.buildCanonical(s, lookup) }
}

test('orphan cross-reference is rejected') {
    def s = ivaluaBase(); s.erp_references << [erp: 'D365FO', entity: 'US01', vendor_id: 'V-1']
    expectThrows('D365FO|US01 has no matching organization') { toCanonical.buildCanonical(s, lookup) }
}

test('conflicting ECC vendor numbers are rejected') {
    def s = ivaluaBase(); s.erp_references << [erp: 'ECC', entity: '2000', vendor_id: 'OTHER']
    expectThrows('ECC vendor number (LIFNR) is client-wide') { toCanonical.buildCanonical(s, lookup) }
}

test('missing mandatory target data is rejected') {
    def s = ivaluaBase(); s.organizations[0].remove('purch_org')
    expectThrows('ECC 1000: purchasingOrg is required') { toCanonical.buildCanonical(s, lookup) }
}

// ------------------------------------------------------------------------------------------------
println 'CanonicalToCremas'
def toCremas = load('CanonicalToCremas')
def canonical = { json(new File(outDir, 'supplier-changed.json').text) }
Map idocCfg = [numbering: 'EXTERNAL', sndpor: 'SAPCPI', sndprn: 'CPI_CLNT', rcvpor: 'SAPECC', rcvprn: 'ECCCLNT100']

test('CREMAS05 carries all company codes in one IDoc') {
    def r = toCremas.buildCremas(canonical(), idocCfg)
    def idoc = new XmlSlurper().parseText(r.xml)
    def a1 = idoc.IDOC.E1LFA1M
    assert idoc.IDOC.EDI_DC40.IDOCTYP.text() == 'CREMAS05'
    assert idoc.IDOC.EDI_DC40.ARCKEY.text() == 'SUP0001234-v7'
    assert a1.LIFNR.text() == 'SUP0001234' && a1.KTOKK.text() == 'KRED' && a1.LAND1.text() == 'NL'
    assert a1.NAME1.text() == 'Acme Precision Components' && a1.NAME2.text() == 'International B.V.'
    assert a1.STCEG.text() == 'NL123456789B01' && a1.SPERR.text() == ''
    assert a1.E1LFB1M*.BUKRS*.text() == ['1000', '2000']
    assert a1.E1LFB1M*.ZTERM*.text() == ['ZB30', 'ZB60']
    assert a1.E1LFM1M.size() == 1 && a1.E1LFM1M.EKORG.text() == '1000'
    assert a1.E1LFBKM.size() == 1 && a1.E1LFBKM.BANKN.text() == '0417164300' && a1.E1LFBKM.BVTYP.text() == 'MAIN'
    assert r.companyCodes == ['1000', '2000'] && r.lifnr == 'SUP0001234'
}

test('Message API wrapper sets correlation properties') {
    def msg = new Message()
    msg.setBody(new File(outDir, 'supplier-changed.json').text)
    [IDOC_SNDPOR: 'SAPCPI', IDOC_SNDPRN: 'CPI_CLNT', IDOC_RCVPOR: 'SAPECC', IDOC_RCVPRN: 'ECCCLNT100', ECC_LastAppliedVersion: '6'].each { k, v -> msg.setProperty(k, v) }
    toCremas.processData(msg)
    assert msg.getProperty('SkipEcc') == 'false'
    assert msg.getProperty('EccCompanyCodes') == '1000,2000'
    assert msg.getProperty('CorrelationId') == 'SUP0001234-v7'
    assert msg.getBody(String).startsWith('<CREMAS05>')
}

test('already applied version is skipped (idempotent, out-of-order safe)') {
    assert toCremas.buildCremas(canonical(), idocCfg + [lastAppliedVersion: '7']).skip.contains('already applied')
    assert toCremas.buildCremas(canonical(), idocCfg + [lastAppliedVersion: '9']).skip
}

test('blocked supplier sets posting and purchasing block') {
    def e = canonical(); e.data.status = 'Blocked'
    def a1 = new XmlSlurper().parseText(toCremas.buildCremas(e, idocCfg).xml).IDOC.E1LFA1M
    assert a1.SPERR.text() == 'X' && a1.SPERM.text() == 'X' && a1.E1LFB1M[0].SPERR.text() == 'X'
}

test('IBAN-only bank account produces a warning instead of a broken segment') {
    def e = canonical(); e.data.bankAccounts[0].remove('bankKey')
    def r = toCremas.buildCremas(e, idocCfg)
    assert r.warnings[0].contains('IBAN-only')
    assert new XmlSlurper().parseText(r.xml).IDOC.E1LFA1M.E1LFBKM.size() == 0
}

test('new supplier uses Ivalua id as external LIFNR') {
    def e = canonical(); e.data.targets.each { it.erpVendorId = null }
    assert toCremas.buildCremas(e, idocCfg).lifnr == 'SUP0001234'
}

test('missing IDoc partner parameters fail fast') {
    expectThrows('IDOC_RCVPRN') { toCremas.buildCremas(canonical(), idocCfg + [rcvprn: null]) }
}

// ------------------------------------------------------------------------------------------------
println 'AleaudToErpStatus'
def toStatus = load('AleaudToErpStatus')
Map correlation = [supplierId: 'SUP0001234', version: 7, correlationId: 'SUP0001234-v7', vendorId: 'SUP0001234', companyCodes: '1000,2000']
Date fixedNow = Date.parse("yyyy-MM-dd'T'HH:mm:ssX", '2026-12-02T09:20:00Z')

test('status 53 becomes Posted with ECC vendor number') {
    def e = toStatus.buildStatus(fixture('aleaud-success.xml'), correlation, fixedNow).event
    assert e.data.status == 'Posted' && e.data.erpVendorId == 'SUP0001234' && e.data.scope == '1000,2000'
    assert e.data.messages[0].text == 'IDoc 0000000004711: Vendor SUP0001234 changed'
    assert e.time == '2026-12-02T09:20:00Z'
    new File(outDir, 'supplier-erp-status-ecc.json').text = JsonOutput.toJson(e)
}

test('status 51 becomes Failed with substituted message') {
    def e = toStatus.buildStatus(fixture('aleaud-error.xml'), correlation, fixedNow).event
    assert e.data.status == 'Failed'
    assert e.data.messages[0].text.endsWith('Reconciliation account 160000 does not exist in company code 2000')
    new File(outDir, 'supplier-erp-status-ecc-failed.json').text = JsonOutput.toJson(e)
}

test('non-final status is ignored') {
    String xml = fixture('aleaud-success.xml').replaceAll('<STATUS>53</STATUS>', '<STATUS>62</STATUS>').replaceAll('091805', '091700')
    assert toStatus.buildStatus(xml, correlation, fixedNow).ignore.contains('not final')
}

// ------------------------------------------------------------------------------------------------
println 'ErpStatusToIvalua'
def toIvalua = load('ErpStatusToIvalua')

test('Posted status writes one ERP reference per company code') {
    def r = toIvalua.buildWriteback(json(new File(outDir, 'supplier-erp-status-ecc.json').text))
    assert r.route == 'WRITEBACK'
    assert r.payload.sup_code == 'SUP0001234'
    assert r.payload.erp_references*.entity == ['1000', '2000']
    assert r.payload.erp_references.every { it.sync_status == 'SYNCED' && it.vendor_id == 'SUP0001234' && it.sync_version == 7 }
}

test('Skipped is dropped and governance alerts are routed to ALERT') {
    def e = json(new File(outDir, 'supplier-erp-status-ecc.json').text)
    e.data.status = 'Skipped'; assert toIvalua.buildWriteback(e).route == 'DROP'
    e.data.status = 'ChangedInErp'; assert toIvalua.buildWriteback(e).route == 'ALERT'
    e.data.status = 'UnmanagedVendor'; assert toIvalua.buildWriteback(e).route == 'ALERT'
}

// ------------------------------------------------------------------------------------------------
println "\n${passed} passed, ${failures.size()} failed"
if (failures) System.exit(1)
