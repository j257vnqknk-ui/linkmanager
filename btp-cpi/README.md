# SAP Integration Suite (CPI): supplier flow owner

CPI owns the end-to-end supplier flow. It receives from Ivalua, maps to the canonical model, applies
Value Mapping, publishes `SupplierChanged`, posts to ECC, and writes the ERP ids back to Ivalua.

iFlows are modelled in the Integration Suite designer, so this folder holds what is code: the Groovy
scripts, the value-mapping source and the iFlow specifications below. The scripts are unit-tested
locally with stand-ins for the CPI API (`tests/stubs`). Run `tools/validate.sh` from the repo root.

| Script | Used in iFlow | Purpose |
|---|---|---|
| `scripts/IvaluaSupplierToCanonical.groovy` | IF_Ivalua_Supplier_To_Canonical | Publish filter, ID cross-reference check, Value Mapping, bank four-eyes gate → `SupplierChanged` v1 |
| `scripts/CanonicalToCremas.groovy` | IF_Supplier_ECC_Subscriber | `SupplierChanged` → IDoc CREMAS05 (all company codes / purchasing orgs in one IDoc) |
| `scripts/AleaudToErpStatus.groovy` | IF_ECC_Aleaud_To_Status | ALEAUD01 status of the CREMAS IDoc → `SupplierErpStatus` v1 |
| `scripts/ErpStatusToIvalua.groovy` | IF_Supplier_Status_To_Ivalua | `SupplierErpStatus` (ECC **and** Dynamics) → Ivalua cross-reference write-back / alert routing |

All scripts run on both the Groovy 2.4 and the Groovy 4 script runtime.

---

## Package artifacts

| Artifact | Type | Notes |
|---|---|---|
| `VM_Supplier` | Value Mapping | Source: `value-mappings/supplier-value-mappings.csv`. Agencies `Ivalua` → `ECC` / `D365FO`. Identifiers: `VendorGroup`, `ReconAccount`, `PaymentTerms`, `PaymentMethod`, `Language`, `Country`, `TaxGroup`. Reuse your existing groups where they exist and keep the identifier names. |
| `SB_SupplierChanged_Send` | Secure parameter | SAS key of rule `cpi-send` (topic `supplier-changed`) |
| `SB_SupplierChanged_Listen` | Secure parameter | SAS key of rule `cpi-listen` (topic `supplier-changed`) |
| `SB_Status_SendListen` | Secure parameter | SAS key of rule `cpi-send-listen` (topic `supplier-erp-status`) |
| `Ivalua_OAuth` | OAuth2 client credentials | Ivalua API for the write-back |
| `ECC_IDoc` | User credentials / principal propagation | IDoc SOAP receiver through Cloud Connector |

If **SAP Advanced Event Mesh** is your enterprise broker, replace the AMQP (Service Bus) channels
below with AEM queues and topics. Use the same topic names and the same application properties.
The Azure side then consumes through an AEM → Service Bus bridge (Solace micro-integration), so the
Logic Apps don't change.

---

## IF_Ivalua_Supplier_To_Canonical

```
Ivalua ──HTTPS──▶ [Content Modifier] ▶ [Script: IvaluaSupplierToCanonical] ▶ <Router SkipPublish>
                                                                         ├─ true  ▶ End (HTTP 200, nothing published)
                                                                         └─ false ▶ AMQP receiver: topic supplier-changed
Exception subprocess: script error (missing value mapping, cross-reference conflict) ▶ alert + HTTP 422 to Ivalua
```

* **Sender:** HTTPS, triggered by Ivalua's outbound call on approve, create or change. Authenticate with
  a client certificate or OAuth. If Ivalua can't push, use a Timer and the Ivalua API with a
  `modified_since` watermark in a Data Store, and keep the rest of the flow the same.
* **Script:** `IvaluaSupplierToCanonical.groovy`. It rejects the message with an exception if a value
  mapping is missing, the cross-reference is inconsistent, or mandatory target data is missing.
  Nothing half-mapped is published.
* **AMQP receiver (Service Bus):** host `<namespace>.servicebus.windows.net`, port 5671, TLS, SASL
  `cpi-send`, destination `topic:supplier-changed`.
  * Message ID ← header `SB_MessageId`, which is `<supplierId>-v<version>`. The topic de-duplicates on it.
  * Application properties ← headers `targetSystems`, `supplierId`, `version` and `eventType`.
    Subscription filters use `targetSystems`.
* **Exactly-once:** the HTTP response is returned only after the broker accepts the message, so Ivalua
  retries on failure. Duplicate detection on the topic absorbs any double sends.

## IF_Supplier_ECC_Subscriber

```
AMQP sender (subscription ecc) ▶ [Content Modifier: SupplierId ← header supplierId]
  ▶ [Data Store Get SupplierEccVersion, entry = ${property.SupplierId}, → property ECC_LastAppliedVersion, no error if missing]
  ▶ [Script: CanonicalToCremas] ▶ <Router SkipEcc> ─ true ▶ End
  ▶ Request-Reply: IDoc receiver (SOAP, ProxyType On-Premise, Cloud Connector location id)
  ▶ [Content Modifier: EccIdocNumber ← XPath //DbId of the IDoc response]
  ▶ [Data Store Write SupplierIdocCorrelation, entry = ${property.EccIdocNumber}, overwrite, 30 days]
     body = {"supplierId":"${property.SupplierId}","version":${property.SupplierVersion},
             "correlationId":"${property.CorrelationId}","vendorId":"${property.EccVendorId}",
             "companyCodes":"${property.EccCompanyCodes}"}
```

* **Externalized parameters:** `IDOC_SNDPOR`, `IDOC_SNDPRN`, `IDOC_RCVPOR`, `IDOC_RCVPRN` and
  `ECC_VendorNumbering` (`EXTERNAL`).
* **Idempotency:** `SupplierEccVersion` is written only when ECC confirms posting (status 53, see
  the next iFlow). A version that failed in ECC can therefore be replayed. Re-sending a version that
  already posted is harmless because the IDoc uses MSGFN `005` (replace).
* **Failure:** an exception leaves the AMQP message unacknowledged. Service Bus redelivers it and
  moves it to the subscription's dead-letter queue after `maxDeliveryCount` attempts. Replay it from
  the DLQ once the cause is fixed.

## IF_ECC_Aleaud_To_Status

```
ECC (ALEAUD01 via SOAP/HTTPS to CPI) ▶ [General Splitter //E1STATE]
  ▶ [Content Modifier: EccIdocNumber ← XPath //DOCNUM]
  ▶ [Data Store Get SupplierIdocCorrelation, entry = ${property.EccIdocNumber}] ▶ [Content Modifier: IdocCorrelation ← ${in.body}]
  ▶ [Script: AleaudToErpStatus] ▶ <Router IgnoreStatus> ─ true ▶ End
  ▶ <Router status = Posted> ▶ [Data Store Write SupplierEccVersion, entry = supplierId, value = version]
  ▶ AMQP receiver: topic supplier-erp-status (Message ID ← SB_MessageId)
  ▶ [Data Store Delete SupplierIdocCorrelation entry]
```

* **ECC prerequisites:** a partner profile with ALE audit for inbound CREMAS. Schedule report
  `RBDSTATE`, or use BDM8, to send ALEAUD back to the CPI logical system.
* **Connectivity:** ECC calls CPI outbound over HTTPS through your web dispatcher or proxy. The Cloud
  Connector only handles calls from BTP into the on-premise system.

## IF_Supplier_Status_To_Ivalua

```
AMQP sender (topic supplier-erp-status, subscription cpi-ivalua-writeback)
  ▶ [Script: ErpStatusToIvalua] ▶ <Router Route>
       ├─ WRITEBACK ▶ HTTP receiver: Ivalua supplier API (OAuth2), PATCH ERP references
       ├─ ALERT     ▶ Alert (mail / Cloud ALM / AIF): vendor changed or created outside Ivalua
       └─ DROP      ▶ End
```

This one iFlow handles status from both ERPs. Ivalua therefore holds the full cross-reference
(ECC LIFNR per company code, D365 vendor account per legal entity), and buyers can see the sync
status per entity.

---

## Ivalua interface assumptions (to confirm with the Ivalua team)

The Ivalua payload shapes are isolated in two scripts. If your tenant differs, adapt only these:

* **Inbound supplier** (`IvaluaSupplierToCanonical`): `sup_code`, `sup_name`, `sup_status`
  (`APPROVED`/`BLOCKED`/…), `previous_status`, `version` (monotonic per supplier), `modified_at`,
  `legal_type`, `vat_number`, `address{}`, `banks[]` with `validation_status` and `approvers[]`,
  `organizations[]` (one per ERP entity, with `erp` = `ECC`/`D365FO`), `erp_references[]`.
* **Write-back** (`ErpStatusToIvalua`): `sup_code` + `erp_references[]` with `vendor_id`,
  `sync_status`, `sync_message`, `sync_version` and `sync_date`.

See the fixture `tests/fixtures/ivalua-supplier-approved.json` for a complete example.
