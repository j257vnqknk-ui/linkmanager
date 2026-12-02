/*
 * iFlow:  IF_Supplier_ECC_Subscriber  (step "Map canonical to CREMAS05")
 * Input:  SupplierChanged v1 event (JSON) from the broker subscription filtered on targetSystems LIKE '%,ECC,%'.
 * Output: IDoc CREMAS05 XML for the IDoc (SOAP) receiver adapter -> Cloud Connector -> ECC.
 *
 * One IDoc per supplier carries ALL ECC company codes / purchasing orgs of the event,
 * because the ECC vendor number (LIFNR, table LFA1) is client-wide.
 *
 * Idempotency / ordering
 *   Property ECC_LastAppliedVersion (read from Data Store "SupplierEccVersion" by supplierId before this step):
 *   if event.version <= last applied version the message is skipped (SkipEcc=true, SkipReason).
 *   MSGFN 005 (replace) makes re-sending the same version harmless.
 *
 * Vendor numbering
 *   ECC_VendorNumbering = EXTERNAL (default): LIFNR = cross-reference id, otherwise the Ivalua supplier id
 *   (vendor account group must use an external number range). Internal numbering is not supported via
 *   CREMAS inbound without an enhancement - see docs/architecture.md, open items.
 *
 * Required properties (externalized parameters):
 *   IDOC_SNDPOR, IDOC_SNDPRN, IDOC_RCVPOR, IDOC_RCVPRN
 * Properties set for the next steps (Data Store write keyed by ECC IDoc number after the call):
 *   SkipEcc, SupplierId, SupplierVersion, CorrelationId, EccVendorId, EccCompanyCodes, EccWarnings
 */
import com.sap.gateway.ip.core.customdev.util.Message
import groovy.json.JsonSlurper
import groovy.xml.MarkupBuilder

Message processData(Message message) {
    def event = new JsonSlurper().parseText(message.getBody(String))
    Map props = message.getProperties()
    Map result = buildCremas(event, [
        lastAppliedVersion: props.ECC_LastAppliedVersion,
        numbering         : props.ECC_VendorNumbering ?: 'EXTERNAL',
        sndpor            : props.IDOC_SNDPOR,
        sndprn            : props.IDOC_SNDPRN,
        rcvpor            : props.IDOC_RCVPOR,
        rcvprn            : props.IDOC_RCVPRN
    ])

    message.setProperty('SupplierId', event.data.supplierId)
    message.setProperty('SupplierVersion', event.data.version)
    message.setProperty('CorrelationId', event.id)
    logIds(message, [SupplierId: event.data.supplierId, SupplierVersion: event.data.version, EccVendorId: result.lifnr])
    if (result.skip) {
        message.setProperty('SkipEcc', 'true')
        message.setProperty('SkipReason', result.skip)
        return message
    }
    message.setProperty('SkipEcc', 'false')
    message.setProperty('EccVendorId', result.lifnr)
    message.setProperty('EccCompanyCodes', result.companyCodes.join(','))
    message.setProperty('EccWarnings', result.warnings.join('; '))
    message.setBody(result.xml)
    return message
}

/** Pure function: canonical event -> [xml, lifnr, companyCodes, warnings] or [skip: reason]. */
Map buildCremas(def event, Map cfg) {
    def d = event.data
    List ecc = d.targets.findAll { it.system == 'ECC' }
    if (!ecc) return [skip: 'Event has no ECC target']

    if (cfg.lastAppliedVersion != null && cfg.lastAppliedVersion.toString().isInteger()
            && (d.version as int) <= (cfg.lastAppliedVersion.toString() as int)) {
        return [skip: "Version ${d.version} already applied (last ${cfg.lastAppliedVersion})".toString()]
    }
    ['sndpor', 'sndprn', 'rcvpor', 'rcvprn'].each {
        if (!cfg[it]) throw new IllegalStateException("Externalized parameter IDOC_${it.toUpperCase()} is not set")
    }

    String lifnr = ecc.find { it.erpVendorId }?.erpVendorId
    if (!lifnr) {
        if (cfg.numbering != 'EXTERNAL') {
            throw new IllegalStateException("No ECC vendor number for ${d.supplierId} and numbering '${cfg.numbering}' is not supported")
        }
        lifnr = d.supplierId.toString().toUpperCase()
    }
    if (lifnr.length() > 10) {
        throw new IllegalStateException("ECC vendor number '${lifnr}' exceeds 10 characters (LIFNR)")
    }

    List<String> warnings = []
    boolean blocked = d.status == 'Blocked'
    def addr = d.addresses.find { it.purpose == 'Main' } ?: d.addresses[0]
    String vat = d.taxIds?.find { it.type == 'VAT' }?.value
    List<String> nameParts = splitName(d.name.toString(), 35)
    String lang = ecc.find { it.language }?.language

    def writer = new StringWriter()
    def xml = new MarkupBuilder(writer)
    xml.doubleQuotes = true
    xml.omitNullAttributes = true
    xml.CREMAS05 {
        IDOC(BEGIN: '1') {
            EDI_DC40(SEGMENT: '1') {
                TABNAM('EDI_DC40')
                DIRECT('2')
                IDOCTYP('CREMAS05')
                MESTYP('CREMAS')
                SNDPOR(cfg.sndpor)
                SNDPRT('LS')
                SNDPRN(cfg.sndprn)
                RCVPOR(cfg.rcvpor)
                RCVPRT('LS')
                RCVPRN(cfg.rcvprn)
                ARCKEY(event.id)
            }
            E1LFA1M(SEGMENT: '1') {
                MSGFN('005')
                LIFNR(lifnr)
                KTOKK(ecc[0].accountGroup)
                LAND1(addr.country)
                NAME1(nameParts[0])
                if (nameParts[1]) NAME2(nameParts[1])
                if (addr.city) ORT01(addr.city.take(35))
                if (addr.postalCode) PSTLZ(addr.postalCode.take(10))
                if (addr.region) REGIO(addr.region.take(3))
                SORTL((d.searchName ?: d.name).toString().toUpperCase().take(10))
                if (addr.street) STRAS(addr.street.take(35))
                if (d.contact?.phone) TELF1(d.contact.phone.take(16))
                if (lang) SPRAS(lang)
                SPERR(blocked ? 'X' : '')
                SPERM(blocked ? 'X' : '')
                if (vat) STCEG(vat.take(20))

                ecc.each { t ->
                    E1LFB1M(SEGMENT: '1') {
                        MSGFN('005')
                        LIFNR(lifnr)
                        BUKRS(t.companyCode)
                        AKONT(t.reconciliationAccount)
                        if (t.paymentTerms) ZTERM(t.paymentTerms)
                        if (t.paymentMethods) ZWELS(t.paymentMethods)
                        SPERR(blocked ? 'X' : '')
                    }
                }
                ecc.unique(false) { it.purchasingOrg }.each { t ->
                    E1LFM1M(SEGMENT: '1') {
                        MSGFN('005')
                        LIFNR(lifnr)
                        EKORG(t.purchasingOrg)
                        if (t.orderCurrency) WAERS(t.orderCurrency)
                        if (t.paymentTerms) ZTERM(t.paymentTerms)
                        SPERM(blocked ? 'X' : '')
                    }
                }
                (d.bankAccounts ?: []).each { b ->
                    if (!b.accountNumber || !b.bankKey) {
                        warnings << "Bank ${b.bankAccountId}: IBAN-only accounts need the CREMAS IBAN extension (not sent)".toString()
                        return
                    }
                    E1LFBKM(SEGMENT: '1') {
                        MSGFN('005')
                        LIFNR(lifnr)
                        BANKS(b.country)
                        BANKL(b.bankKey.take(15))
                        BANKN(b.accountNumber.take(18))
                        BVTYP(b.bankAccountId.take(4))
                        if (b.bankName) BANKA(b.bankName.take(60))
                        if (b.swift) SWIFT(b.swift)
                        if (b.accountHolder) KOINH(b.accountHolder.take(60))
                    }
                }
            }
        }
    }
    return [xml: writer.toString(), lifnr: lifnr, companyCodes: ecc*.companyCode, warnings: warnings]
}

/** Splits a long name over NAME1/NAME2 on a word boundary where possible. */
List<String> splitName(String name, int len) {
    if (name.length() <= len) return [name, null]
    int cut = name.lastIndexOf(' ', len)
    if (cut <= 0) cut = len
    return [name.substring(0, cut).trim(), name.substring(cut).trim().take(len)]
}

/** Adds searchable custom header properties to the CPI message processing log (MPL). */
void logIds(Message message, Map ids) {
    if (!binding.hasVariable('messageLogFactory')) return   // not available in local tests
    def log = messageLogFactory.getMessageLog(message)
    ids.each { k, v -> if (v != null && v.toString()) log?.addCustomHeaderProperty(k.toString(), v.toString()) }
}
