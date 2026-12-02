# Supplier integration: Ivalua → SAP ECC + Dynamics 365

Ivalua is the golden source for suppliers. SAP Integration Suite (CPI) runs the end-to-end flow and
connects SAP. Azure Integration Services connects only Dynamics 365. One canonical `SupplierChanged`
event travels between them over a broker, and each ERP returns its vendor number, which CPI writes
back to Ivalua.

Architecture, design rules and open items: **[docs/architecture.md](docs/architecture.md)**.

## Repository layout

```
contracts/                 Canonical event contracts (JSON Schema, CloudEvents 1.0) + examples
  supplier-changed.v1.schema.json
  supplier-erp-status.v1.schema.json
btp-cpi/                   SAP Integration Suite (flow owner)
  scripts/                 Groovy scripts for the iFlows (mapping, CREMAS, ALEAUD, Ivalua write-back)
  value-mappings/          Source of the CPI Value Mapping group VM_Supplier
  tests/                   Local test harness, CPI API stubs, fixtures
  README.md                iFlow specifications to build in the Integration Suite designer
azure/
  infra/main.bicep         Service Bus topics/subscriptions/DLQ, Logic App Standard, xref table, RBAC, alerts
  logicapp/                Logic Apps Standard project (Dynamics 365 F&O subscriber + change monitor)
tools/                     validate.sh, schema validator, workflow linter
```

## Validate locally

Requires Groovy 2.4+ and Python 3 with `jsonschema`.

```bash
tools/validate.sh
```

This runs:

* the CPI script tests: mapping, value mapping, cross-reference checks, the four-eyes bank gate,
  CREMAS05, ALEAUD and the write-back;
* a check of the generated events and the examples against the contracts;
* a static lint of the Logic Apps workflows: references, `runAfter`, parameters and Service Bus
  operation IDs.

CI runs the same checks and compiles the Bicep: `.github/workflows/validate.yml`.

## Deploy (Azure side)

```bash
az deployment group create -g <rg> -f azure/infra/main.bicep \
  -p prefix=supint env=dev d365BaseUrl=https://<env>.operations.dynamics.com

cd azure/logicapp && zip -r ../logicapp.zip . -x 'local.settings*'
az logicapp deployment source config-zip -g <rg> -n <logicAppName> --src ../logicapp.zip
```

Then, in D365 F&O:

1. Register the Logic App's managed identity under **Microsoft Entra applications**. The client ID is
   in the enterprise application of output `logicAppPrincipalId`. Map it to an integration user whose
   security role only maintains vendors and vendor bank accounts.
2. Business events: create a Service Bus queue endpoint for `d365-vendor-events`, using the SAS rule
   `d365-business-events-send` stored in Key Vault. Activate the vendor create/update events on it.
3. Remove vendor create and edit rights on Ivalua-owned fields from all other roles (single point of creation).

For the CPI side, follow [btp-cpi/README.md](btp-cpi/README.md).
