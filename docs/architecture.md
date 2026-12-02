# Supplier integration: Ivalua → SAP ECC + Dynamics 365

## Decision

* **Ivalua is the golden source** for suppliers.
* **SAP Integration Suite (CPI) owns the end-to-end flow** and connects the SAP side.
* **Azure Integration Services only connects Dynamics.**
* One canonical **`SupplierChanged`** event travels between the platforms over a broker.
* No point-to-point links, and the two platforms never both orchestrate the same flow.

```mermaid
flowchart LR
    IV[Ivalua<br/>golden source] -- approved / created / changed --> CPI1
    subgraph BTP[SAP BTP Integration Suite: flow owner]
        CPI1[IF_Ivalua_Supplier_To_Canonical<br/>canonical model + Value Mapping<br/>+ ID cross-reference check]
        CPI2[IF_Supplier_ECC_Subscriber<br/>CREMAS05]
        CPI3[IF_ECC_Aleaud_To_Status]
        CPI4[IF_Supplier_Status_To_Ivalua]
    end
    subgraph BROKER[Broker: Service Bus or AEM]
        T1[(topic<br/>supplier-changed)]
        T2[(topic<br/>supplier-erp-status)]
    end
    subgraph AZ[Azure Integration Services: Dynamics only]
        LA1[Logic App<br/>d365-supplier-upsert]
        LA2[Logic App<br/>d365-vendor-change-monitor]
        XR[(Table<br/>SupplierXref)]
    end
    CPI1 --> T1
    T1 -- "sub ecc: targetSystems LIKE %,ECC,%" --> CPI2
    CPI2 -- IDoc via Cloud Connector --> ECC[SAP ECC]
    ECC -- ALEAUD --> CPI3 --> T2
    T1 -- "sub d365fo: targetSystems LIKE %,D365FO,%" --> LA1
    LA1 -- OData VendorsV2 / VendorBankAccounts --> D365[D365 Finance & Operations]
    LA1 <--> XR
    LA1 --> T2
    D365 -- business events --> Q[(queue<br/>d365-vendor-events)] --> LA2 --> T2
    LA2 <--> XR
    T2 -- sub cpi-ivalua-writeback --> CPI4 -- ERP ids + sync status --> IV
```

## Flow

1. **Ivalua → CPI.** When a supplier is approved, created or changed, CPI maps it to the canonical
   model and applies Value Mapping per target. Payment terms, account and vendor group,
   reconciliation account, payment method, country and language are mapped. CPI also checks
   Ivalua's ERP cross-reference: no orphan or duplicate references, and only one ECC LIFNR.
   `IvaluaSupplierToCanonical.groovy`.
2. **Publish.** CPI sends the event to topic `supplier-changed` with
   `MessageId = <supplierId>-v<version>`, which the topic de-duplicates on. The application property
   `targetSystems` drives the subscription filters.
3. **ECC subscriber (BTP).** CPI builds one CREMAS05 IDoc per supplier carrying all company codes
   (E1LFB1M) and purchasing orgs (E1LFM1M), and posts it through the Cloud Connector.
   `CanonicalToCremas.groovy`.
4. **Dynamics subscriber (Azure).** The Logic App `d365-supplier-upsert` upserts `VendorsV2` and
   `VendorBankAccounts` per legal entity through OData. It authenticates with its managed identity.
5. **Return path.**
   * ECC: ALEAUD → `AleaudToErpStatus.groovy` → `supplier-erp-status`.
   * Dynamics: the upsert workflow publishes `Posted`/`Failed` directly. Business events → queue →
     `d365-vendor-change-monitor` raise governance alerts.
   * CPI `ErpStatusToIvalua.groovy` writes the ERP vendor ids and sync status back to Ivalua.

## Contracts

| Contract | Schema | Example |
|---|---|---|
| `SupplierChanged` v1 | `contracts/supplier-changed.v1.schema.json` | `contracts/examples/supplier-changed.example.json` |
| `SupplierErpStatus` v1 | `contracts/supplier-erp-status.v1.schema.json` | `contracts/examples/supplier-erp-status.example.json` |

Both use a CloudEvents 1.0 envelope. Value mapping is already applied inside `targets[]`, so the
subscribers never re-map codes, and mapping stays in one place. Breaking changes need a new type
(`…v2`) on the same topic, and both versions run side by side while subscribers migrate.

## Design rules, and how the code enforces them

| Rule | Implementation |
|---|---|
| **Single point of creation** | Block vendor creation and edits to Ivalua-owned fields in ECC and in D365 (security roles). `d365-vendor-change-monitor` detects violations (`ChangedInErp`, `UnmanagedVendor`) and CPI routes them to an alert. Echoes of the integration's own writes are suppressed (`ECHO_SUPPRESSION_MINUTES`). For ECC, add a field-status / authorization lock on LFA1/LFBK for dialog users. |
| **Field ownership** | Only global fields are sent: name, address, tax id, contact, bank and block status. Legal-entity or company-code specific values come from Ivalua's per-entity organizations, or stay owned by the ERP if you don't model them in Ivalua. |
| **Idempotency** | The key is `supplierId + version`. Service Bus duplicate detection on `MessageId`. D365: `SupplierXref.LastVersion` per legal entity, so older or equal versions are skipped. ECC: Data Store `SupplierEccVersion` (written on status 53) plus MSGFN 005. |
| **Ordering** | Out-of-order versions are skipped by the version check; nothing relies on broker ordering. |
| **Dead-letter + replay** | Peek-lock with `maxDeliveryCount` (default 5) and explicit dead-lettering with a reason. Replay from the DLQ with Service Bus Explorer after the fix. It's safe because of the idempotency key. |
| **Monitoring** | CPI MPL custom headers `SupplierId`, `SupplierVersion` and `EccVendorId` are searchable in Cloud ALM / Integration Suite. Azure: Log Analytics, an alert on dead-lettered messages, and run IDs in the failure text. Every status event carries `correlationId` = the original event ID. |
| **Bank data security** | Only bank accounts that Ivalua validated and that ≥ 2 distinct approvers signed off (four-eyes) are published. Everything is TLS in transit. Logic App run history hides event and bank payloads (`secureData`). The xref storage is Entra-only, with shared keys disabled. Keep D365's vendor bank account change approval switched on as a second control. |
| **GDPR** | `containsPersonalData = true` for sole proprietors and natural persons. Retention: Service Bus TTL is 14 days, the CPI Data Store 30 days, and logs carry ids only, not payloads. |
| **No dual-write / no direct Ivalua connectors** | Dynamics is reached only through this Logic App. Switch off Ivalua's own ERP connectors. |

## S/4HANA readiness

When ECC moves to S/4HANA (RISE), add a new subscriber iFlow: `SupplierChanged` → Business Partner,
through the BP API / CVI or MDG. Then retire the ECC subscriber. Ivalua, the canonical contract and
the Dynamics side don't change.

## Decisions taken, and open items to confirm

1. **Dynamics flavour:** built for **Finance & Operations** (`VendorsV2`, `VendorBankAccounts`, business
   events). If you mean **Business Central**, swap the HTTP actions for API v2 `vendors` /
   `vendorBankAccounts` and BC webhooks. The contracts and CPI stay the same.
2. **Broker:** Azure Service Bus topics are implemented. For SAP AEM, see `btp-cpi/README.md`.
3. **ECC vendor numbering:** external numbering is assumed (LIFNR = cross-reference id, or the Ivalua
   supplier code ≤ 10 characters). Internal numbering needs an enhancement in CREMAS inbound, or a BAPI/proxy.
4. **IBAN in ECC:** standard CREMAS05 has no IBAN field. IBAN-only accounts are reported as a warning and
   not sent. Decide between a CREMAS extension (TIBAN) and posting bank data through a BAPI/proxy.
5. **Ivalua payload shapes:** assumed. They're isolated in `IvaluaSupplierToCanonical.groovy` and
   `ErpStatusToIvalua.groovy`.
6. **D365 business event payload:** the field names for vendor account and legal entity depend on the
   event (custom business event vs. data event). They're handled with fallbacks in
   `d365-vendor-change-monitor`, so confirm them against the event catalog.
7. **D365 fields to verify** in your environment: `SalesTaxGroupCode` and `IsDefaultBankAccount`. Also check
   that the integration user's legal entities match the `legalEntity` codes in Ivalua.
8. **Initial load:** use D365 Data Management package import (and LSMW/BAPI for ECC) for the
   initial bulk load, then seed `SupplierXref` and the Ivalua cross-reference before go-live.
