#!/usr/bin/env bash
# Runs every local check: CPI Groovy script tests, contract validation of the generated events
# and examples, and static linting of the Logic Apps workflows.
# Requires: groovy (2.4+), python3 with jsonschema.
set -euo pipefail
cd "$(dirname "$0")/.."

OUT="${1:-build/test-output}"
mkdir -p "$OUT"

echo "== CPI Groovy scripts"
groovy -cp btp-cpi/tests/stubs btp-cpi/tests/RunTests.groovy "$OUT"

echo "== Contracts"
python3 -I tools/validate_events.py contracts/supplier-changed.v1.schema.json \
  "$OUT"/supplier-changed*.json contracts/examples/supplier-changed.example.json
python3 -I tools/validate_events.py contracts/supplier-erp-status.v1.schema.json \
  "$OUT"/supplier-erp-status*.json contracts/examples/supplier-erp-status.example.json

echo "== Logic Apps workflows"
python3 -I tools/lint_workflows.py azure/logicapp contracts/supplier-erp-status.v1.schema.json

echo "All checks passed."
