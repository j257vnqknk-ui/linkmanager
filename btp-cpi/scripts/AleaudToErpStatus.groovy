/*
 * iFlow:  IF_ECC_Aleaud_To_Status  (step "Map ALEAUD to SupplierErpStatus")
 * Input:  ALEAUD01 IDoc XML sent by ECC (BD87/RBDSTATE) for the inbound CREMAS IDoc.
 *         The iFlow splits ALEAUD per E1STATE and reads Data Store "SupplierIdocCorrelation"
 *         (entry id = ECC IDoc number = E1STATE/DOCNUM) into property IdocCorrelation (JSON):
 *         {"supplierId":"...","version":7,"correlationId":"SUP-v7","vendorId":"...","companyCodes":"1000,2000"}
 * Output: SupplierErpStatus v1 event (JSON) to publish on topic supplier-erp-status.
 *
 * Status mapping (IDoc status of the inbound IDoc in ECC):
 *   53                         -> Posted
 *   51, 56, 60, 61, 63, 65, 66 -> Failed
 *   anything else (64, 62, 50) -> not final: IgnoreStatus=true, no event published
 */
import com.sap.gateway.ip.core.customdev.util.Message
import groovy.json.JsonOutput
import groovy.json.JsonSlurper

@groovy.transform.Field static final Set<String> SUCCESS = ['53'] as Set
@groovy.transform.Field static final Set<String> FAILURE = ['51', '56', '60', '61', '63', '65', '66'] as Set

Message processData(Message message) {
    def correlationJson = message.getProperty('IdocCorrelation')
    def correlation = correlationJson ? new JsonSlurper().parseText(correlationJson.toString()) : [:]
    Map result = buildStatus(message.getBody(String), correlation, new Date())
    if (result.ignore) {
        message.setProperty('IgnoreStatus', 'true')
        message.setProperty('IgnoreReason', result.ignore)
        return message
    }
    message.setProperty('IgnoreStatus', 'false')
    logIds(message, [SupplierId: result.event.data.supplierId, EccVendorId: result.event.data.erpVendorId, ErpStatus: result.event.data.status])
    message.setHeader('SB_MessageId', result.event.id)
    message.setHeader('eventType', 'SupplierErpStatus')
    message.setBody(JsonOutput.toJson(result.event))
    return message
}

Map buildStatus(String aleaudXml, Map correlation, Date now) {
    def root = newXmlSlurper().parseText(aleaudXml)
    List states = root.'**'.findAll { it.name() == 'E1STATE' }.collect { it }
    if (states.isEmpty()) return [ignore: 'No E1STATE segment in ALEAUD']

    // Latest status wins: by LOGDAT+LOGTIM when ECC sends them, otherwise the last in document order.
    def state = states.any { it.LOGDAT.text() }
            ? states.max { s -> "${s.LOGDAT.text()}${s.LOGTIM.text()}".toString() }
            : states.last()
    String code = state.STATUS.text().trim()
    String docnum = state.DOCNUM.text().trim()
    String status = code in SUCCESS ? 'Posted' : code in FAILURE ? 'Failed' : null
    if (!status) return [ignore: "IDoc ${docnum} status ${code} is not final".toString()]

    def prtob = state.'**'.find { it.name() == 'E1PRTOB' && it.OBJTYPE.text().trim() == 'LFA1' }
    String vendorId = prtob?.OBJKEY?.text()?.trim() ?: correlation.vendorId
    String text = [1, 2, 3, 4].inject(state.STATXT.text().trim()) { String t, int i ->
        t.replace("&${i}".toString(), state."STAPA${i}".text().trim())
    }.replace('&', '').trim()

    String scope = correlation.companyCodes ?: ''
    Map data = [
        supplierId   : correlation.supplierId ?: null,
        version      : correlation.version ?: null,
        correlationId: correlation.correlationId ?: null,
        system       : 'ECC',
        scope        : scope,
        status       : status,
        erpVendorId  : vendorId ?: null,
        messages     : text ? [[severity: status == 'Posted' ? 'Info' : 'Error', code: "IDOC-${code}".toString(), text: "IDoc ${docnum}: ${text}".toString()]] : []
    ]
    Map event = [
        specversion    : '1.0',
        id             : "ECC-${docnum}-${code}".toString(),
        type           : 'com.supplier.erpstatus.v1',
        source         : '/sap/ecc',
        subject        : (correlation.supplierId ?: vendorId ?: docnum).toString(),
        time           : now.format("yyyy-MM-dd'T'HH:mm:ss'Z'", TimeZone.getTimeZone('UTC')),
        datacontenttype: 'application/json',
        data           : data
    ]
    return [event: event]
}

/**
 * XmlSlurper moved from groovy.util (Groovy 2.4 runtime) to groovy.xml (Groovy 4 runtime).
 * Resolving it reflectively keeps this script working on both CPI script runtimes.
 */
def newXmlSlurper() {
    Class type = ['groovy.xml.XmlSlurper', 'groovy.util.XmlSlurper'].findResult {
        try { Class.forName(it, true, this.class.classLoader) } catch (ClassNotFoundException ignored) { null }
    }
    return type.newInstance()
}

/** Adds searchable custom header properties to the CPI message processing log (MPL). */
void logIds(Message message, Map ids) {
    if (!binding.hasVariable('messageLogFactory')) return   // not available in local tests
    def log = messageLogFactory.getMessageLog(message)
    ids.each { k, v -> if (v != null && v.toString()) log?.addCustomHeaderProperty(k.toString(), v.toString()) }
}
