/*
 * iFlow:  IF_Supplier_Status_To_Ivalua  (step "Map status to Ivalua write-back")
 * Input:  SupplierErpStatus v1 event (JSON) from topic supplier-erp-status (published by the ECC
 *         ALEAUD iFlow and by the Azure Logic App for Dynamics 365).
 * Output: Ivalua supplier ERP-reference update (JSON) so Ivalua holds the full cross-reference and
 *         buyers can see the sync status per ERP entity.
 *
 * Routing properties:
 *   Route = WRITEBACK  Posted / Failed            -> call Ivalua
 *   Route = ALERT      ChangedInErp / UnmanagedVendor (governance violations) -> alert channel / Cloud ALM
 *   Route = DROP       Skipped (duplicate or out-of-order version, nothing changed)
 *
 * NOTE: The Ivalua write-back payload shape (sup_code / erp_references) is an assumption; adjust
 *       to your Ivalua inbound interface definition.
 */
import com.sap.gateway.ip.core.customdev.util.Message
import groovy.json.JsonOutput
import groovy.json.JsonSlurper

@groovy.transform.Field static final Map<String, String> SYNC_STATUS = [Posted: 'SYNCED', Failed: 'ERROR']

Message processData(Message message) {
    def event = new JsonSlurper().parseText(message.getBody(String))
    Map result = buildWriteback(event)
    message.setProperty('Route', result.route)
    logIds(message, [SupplierId: event.data.supplierId, ErpSystem: event.data.system, ErpStatus: event.data.status])
    message.setProperty('SupplierId', event.data.supplierId ?: '')
    if (result.payload != null) {
        message.setBody(JsonOutput.toJson(result.payload))
    }
    return message
}

Map buildWriteback(def event) {
    def d = event.data
    switch (d.status) {
        case 'Skipped':
            return [route: 'DROP']
        case ['ChangedInErp', 'UnmanagedVendor']:
            return [route: 'ALERT']
    }
    if (!d.supplierId) {
        throw new IllegalStateException("Status event ${event.id} for ${d.system} has no supplierId; cannot write back")
    }
    String message = (d.messages ?: []).collect { it.text }.join(' | ').take(1000)
    List scopes = d.scope.toString().split(',')*.trim().findAll { it }
    Map payload = [
        sup_code      : d.supplierId,
        erp_references: scopes.collect { scope ->
            [
                erp         : d.system,
                entity      : scope,
                vendor_id   : d.erpVendorId,
                sync_status : SYNC_STATUS[d.status],
                sync_message: message,
                sync_version: d.version,
                sync_date   : event.time
            ]
        }
    ]
    return [route: 'WRITEBACK', payload: payload]
}

/** Adds searchable custom header properties to the CPI message processing log (MPL). */
void logIds(Message message, Map ids) {
    if (!binding.hasVariable('messageLogFactory')) return   // not available in local tests
    def log = messageLogFactory.getMessageLog(message)
    ids.each { k, v -> if (v != null && v.toString()) log?.addCustomHeaderProperty(k.toString(), v.toString()) }
}
