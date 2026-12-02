/*
 * iFlow:  IF_Ivalua_Supplier_To_Canonical  (step "Map to canonical")
 * Input:  Ivalua supplier payload (JSON) as received from the Ivalua outbound call.
 * Output: SupplierChanged v1 canonical event (contracts/supplier-changed.v1.schema.json).
 *
 * Responsibilities
 *  1. Publish filter    - only APPROVED / BLOCKED suppliers are published; anything else sets SkipPublish=true.
 *  2. Cross-reference   - validates Ivalua's ERP id cross-reference (orphans, duplicates, ECC LIFNR is global).
 *  3. Value mapping     - applies the CPI Value Mapping groups (agency "Ivalua" -> "ECC" / "D365FO").
 *                         A missing mapping is a hard error: nothing half-mapped is ever published.
 *  4. Bank data gate    - only bank accounts validated by Ivalua AND approved by >= 2 distinct people
 *                         (four-eyes) are published; the rest are withheld and reported.
 *
 * Properties set:  SkipPublish, SupplierId, SupplierVersion, BankAccountsWithheld
 * Headers set:     SB_MessageId, SB_SessionId, targetSystems, supplierId, version, eventType
 *                  (map these to AMQP application properties in the receiver adapter)
 *
 * NOTE: The Ivalua field names below (sup_code, organizations, erp_references, ...) are the
 *       assumed shape of your Ivalua outbound supplier interface. Adjust ONLY this script if
 *       your tenant's payload differs; the canonical contract stays the same.
 */
import com.sap.gateway.ip.core.customdev.util.Message
import com.sap.it.api.ITApiFactory
import com.sap.it.api.mapping.ValueMappingApi
import groovy.json.JsonOutput
import groovy.json.JsonSlurper

@groovy.transform.Field static final String SOURCE_AGENCY = 'Ivalua'
@groovy.transform.Field static final Map<String, String> STATUS_MAP = [APPROVED: 'Active', BLOCKED: 'Blocked']
@groovy.transform.Field static final Set<String> TARGET_SYSTEMS = ['ECC', 'D365FO'] as Set

Message processData(Message message) {
    def ivalua = new JsonSlurper().parseText(message.getBody(String))
    ValueMappingApi vmApi = ITApiFactory.getApi(ValueMappingApi.class, null)
    Closure<String> lookup = { String identifier, String targetAgency, String value ->
        value == null ? null : vmApi.getMappedValue(SOURCE_AGENCY, identifier, value, targetAgency, identifier)
    }

    Map result = buildCanonical(ivalua, lookup)
    message.setProperty('SupplierId', ivalua.sup_code)
    message.setProperty('SupplierVersion', ivalua.version)
    logIds(message, [SupplierId: ivalua.sup_code, SupplierVersion: ivalua.version])

    if (result.skip) {
        message.setProperty('SkipPublish', 'true')
        message.setProperty('SkipReason', result.skip)
        return message
    }

    Map event = result.event
    message.setProperty('SkipPublish', 'false')
    message.setProperty('BankAccountsWithheld', result.withheldBanks.join(','))
    message.setHeader('SB_MessageId', event.id)            // enables broker duplicate detection
    message.setHeader('SB_SessionId', event.subject)       // per-supplier ordering where sessions are used
    message.setHeader('eventType', 'SupplierChanged')
    message.setHeader('supplierId', event.subject)
    message.setHeader('version', String.valueOf(event.data.version))
    // Leading/trailing commas make "LIKE '%,D365FO,%'" subscription filters unambiguous.
    message.setHeader('targetSystems', ',' + event.data.targets*.system.unique().join(',') + ',')
    message.setBody(JsonOutput.toJson(event))
    return message
}

/**
 * Pure mapping function (no CPI API access) so it can be unit tested locally.
 * @return [skip: reason] or [event: Map, withheldBanks: List<String>]
 */
Map buildCanonical(def s, Closure<String> lookup) {
    List<String> errors = []

    String status = STATUS_MAP[(s.sup_status ?: '').toString().toUpperCase()]
    if (!status) {
        return [skip: "Supplier status '${s.sup_status}' is not publishable".toString()]
    }
    require(errors, s.sup_code, 'sup_code')
    require(errors, s.sup_name, 'sup_name')
    if (!(s.version instanceof Number) || s.version < 1) errors << 'version must be a positive integer'
    if (!s.address?.country) errors << 'address.country is required'

    // ---- cross-reference check -------------------------------------------------------------
    List orgs = (s.organizations ?: []) as List
    List refs = (s.erp_references ?: []) as List
    orgs.findAll { !(it.erp in TARGET_SYSTEMS) }.each { errors << "Unknown ERP '${it.erp}' in organizations".toString() }
    refs.groupBy { "${it.erp}|${it.entity}".toString() }.each { key, list ->
        if (list.size() > 1) errors << "Duplicate ERP reference for ${key}".toString()
        if (!orgs.any { "${it.erp}|${it.entity}".toString() == key }) errors << "ERP reference ${key} has no matching organization (orphan)".toString()
    }
    def eccVendorIds = refs.findAll { it.erp == 'ECC' && it.vendor_id }*.vendor_id.unique()
    if (eccVendorIds.size() > 1) errors << "ECC vendor number (LIFNR) is client-wide but references differ: ${eccVendorIds}".toString()
    if (orgs.isEmpty()) errors << 'Supplier has no ERP organizations to distribute to'

    // ---- targets (value mapping applied per target) -----------------------------------------
    String country = s.address?.country?.toString()?.toUpperCase()
    List targets = orgs.findAll { it.erp in TARGET_SYSTEMS }.collect { org ->
        String vendorId = refs.find { it.erp == org.erp && it.entity == org.entity }?.vendor_id
        Closure<String> vm = { String id, String value -> mapped(errors, lookup, id, org.erp, value, org.entity) }
        if (org.erp == 'ECC') {
            prune([
                system               : 'ECC',
                companyCode          : org.entity,
                purchasingOrg        : org.purch_org,
                accountGroup         : vm('VendorGroup', org.vendor_category),
                reconciliationAccount: vm('ReconAccount', org.vendor_category),
                paymentTerms         : vm('PaymentTerms', org.payment_terms),
                paymentMethods       : vm('PaymentMethod', org.payment_method),
                orderCurrency        : org.currency,
                language             : vm('Language', country),
                erpVendorId          : eccVendorIds ? eccVendorIds[0] : null
            ], ['erpVendorId'])
        } else {
            prune([
                system         : 'D365FO',
                legalEntity    : org.entity,
                vendorGroup    : vm('VendorGroup', org.vendor_category),
                paymentTerms   : vm('PaymentTerms', org.payment_terms),
                currency       : org.currency,
                countryRegionId: vm('Country', country),
                taxGroup       : org.tax_group ? vm('TaxGroup', org.tax_group) : null,
                erpVendorId    : vendorId
            ], ['erpVendorId'])
        }
    }
    Map<String, List<String>> requiredPerSystem = [
        ECC   : ['purchasingOrg', 'accountGroup', 'reconciliationAccount'],
        D365FO: ['vendorGroup', 'currency', 'countryRegionId']
    ]
    targets.each { t ->
        requiredPerSystem[t.system].findAll { !t[it] }.each { field ->
            errors << "${t.system} ${t.companyCode ?: t.legalEntity}: ${field} is required".toString()
        }
    }

    // ---- bank accounts: validated + four-eyes only --------------------------------------------
    List withheld = []
    List banks = ((s.banks ?: []) as List).findAll { b ->
        boolean ok = b.validation_status == 'VALIDATED' && ((b.approvers ?: []) as List).unique().size() >= 2
        if (!ok) withheld << (b.bank_id ?: '?').toString()
        ok
    }.collect { b ->
        prune([
            bankAccountId: b.bank_id,
            iban         : b.iban?.toString()?.replaceAll('\\s', '')?.toUpperCase(),
            swift        : b.bic?.toString()?.toUpperCase(),
            accountNumber: b.account_number,
            bankKey      : b.bank_key,
            bankName     : b.bank_name,
            accountHolder: b.holder,
            country      : b.country?.toString()?.toUpperCase(),
            currency     : b.currency,
            isPrimary    : b.is_primary == true,
            approvedBy   : ((b.approvers ?: []) as List).unique()
        ])
    }

    if (errors) {
        throw new IllegalStateException("Supplier ${s.sup_code} v${s.version} rejected: " + errors.join('; '))
    }

    boolean isPerson = (s.legal_type ?: '').toString().toUpperCase() in ['INDIVIDUAL', 'PERSON', 'SOLE_PROPRIETOR']
    String previous = (s.previous_status ?: '').toString().toUpperCase()
    String changeType = status == 'Blocked' ? 'Blocked'
            : previous == 'BLOCKED' ? 'Unblocked'
            : refs.isEmpty() ? 'Created' : 'Updated'

    Map data = prune([
        supplierId          : s.sup_code,
        version             : s.version,
        changeType          : changeType,
        status              : status,
        partyType           : isPerson ? 'Person' : 'Organization',
        containsPersonalData: isPerson,
        name                : s.sup_name,
        searchName          : s.sup_name.toString().toUpperCase().take(20),
        person              : isPerson ? prune([firstName: s.first_name, lastName: s.last_name]) : null,
        taxIds              : s.vat_number ? [prune([type: 'VAT', country: (s.vat_country ?: country)?.toString()?.toUpperCase(), value: s.vat_number])] : null,
        addresses           : [prune([
            purpose   : 'Main',
            street    : s.address.street,
            city      : s.address.city,
            postalCode: s.address.zip,
            region    : s.address.region,
            country   : country
        ])],
        contact             : (s.email || s.phone) ? prune([email: s.email, phone: s.phone]) : null,
        bankAccounts        : banks,
        targets             : targets
    ])

    Map event = [
        specversion    : '1.0',
        id             : "${s.sup_code}-v${s.version}".toString(),
        type           : 'com.supplier.changed.v1',
        source         : '/ivalua/suppliers',
        subject        : s.sup_code,
        time           : s.modified_at,
        datacontenttype: 'application/json',
        data           : data
    ]
    return [event: event, withheldBanks: withheld]
}

/* ------------------------------------------------------------------------------------------- */

String mapped(List<String> errors, Closure<String> lookup, String identifier, String targetAgency, String value, def entity) {
    if (value == null || value.toString().isEmpty()) return null
    String result = lookup(identifier, targetAgency, value.toString())
    if (result == null || result.isEmpty()) {
        errors << "No value mapping ${SOURCE_AGENCY}/${identifier}='${value}' -> ${targetAgency} (entity ${entity})".toString()
    }
    return result
}

void require(List<String> errors, def value, String field) {
    if (value == null || value.toString().trim().isEmpty()) errors << "${field} is required".toString()
}

/** Removes null / empty values, except keys listed in keepNull (kept as explicit null). */
Map prune(Map m, List<String> keepNull = []) {
    m.findAll { k, v -> (k in keepNull) || !(v == null || (v instanceof Collection && v.isEmpty()) || (v instanceof String && v.isEmpty())) }
}

/** Adds searchable custom header properties to the CPI message processing log (MPL). */
void logIds(Message message, Map ids) {
    if (!binding.hasVariable('messageLogFactory')) return   // not available in local tests
    def log = messageLogFactory.getMessageLog(message)
    ids.each { k, v -> if (v != null && v.toString()) log?.addCustomHeaderProperty(k.toString(), v.toString()) }
}
