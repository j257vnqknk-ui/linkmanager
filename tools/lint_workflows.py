#!/usr/bin/env python3
"""Static checks for the Logic Apps Standard project (no Azure runtime needed).

Checks per workflow.json:
  * every runAfter entry points to a sibling action in the same scope
  * every outputs()/body()/result()/actions() reference names an existing action
  * every items() reference names an enclosing Foreach
  * every variables() reference names an initialized variable
  * every parameters() reference exists in parameters.json
  * every Service Bus operationId is a documented built-in operation
  * status events built in Compose actions only use fields from the SupplierErpStatus contract

Usage: lint_workflows.py <logicapp-dir> <supplier-erp-status.schema.json>
"""
import json
import pathlib
import re
import sys

# Verified against the Service Bus built-in connector reference (Logic Apps Standard).
SERVICE_BUS_OPERATIONS = {
    "peekLockTopicMessagesV2", "peekLockQueueMessagesV2", "receiveTopicMessages", "receiveQueueMessages",
    "completeTopicMessageV2", "completeQueueMessageV2", "abandonTopicMessageV2", "abandonQueueMessageV2",
    "deadLetterTopicMessageV2", "deadLetterQueueMessageV2", "sendMessage", "sendMessages",
}
REF = re.compile(r"\b(outputs|body|result|actions|items|variables|parameters)\('([^']+)'\)")


def walk_actions(actions, scope_path, foreach_stack, out):
    """Collect (name, action, siblings, foreach_stack) for every action, recursively."""
    for name, action in actions.items():
        out.append((name, action, set(actions), list(foreach_stack), scope_path))
        stack = foreach_stack + [name] if action.get("type") == "Foreach" else foreach_stack
        if "actions" in action:
            walk_actions(action["actions"], scope_path + [name], stack, out)
        if "else" in action and "actions" in action["else"]:
            walk_actions(action["else"]["actions"], scope_path + [name, "else"], stack, out)
        for case in action.get("cases", {}).values():
            walk_actions(case.get("actions", {}), scope_path + [name], stack, out)


def strings(node):
    if isinstance(node, str):
        yield node
    elif isinstance(node, dict):
        for k, v in node.items():
            if k in ("actions", "else"):
                continue  # nested actions are checked on their own
            yield k
            yield from strings(v)
    elif isinstance(node, list):
        for v in node:
            yield from strings(v)


def lint(path, params, status_fields, status_data_fields):
    wf = json.loads(path.read_text(encoding="utf-8"))
    d = wf["definition"]
    errors = []
    collected = []
    walk_actions(d["actions"], [], [], collected)
    all_actions = {name for name, *_ in collected}
    variables = {
        v["name"]
        for _, a, *_ in collected if a.get("type") == "InitializeVariable"
        for v in a["inputs"]["variables"]
    }
    entries = [(n, t, set(d["triggers"]), [], ["trigger"]) for n, t in d["triggers"].items()] + collected

    for name, action, siblings, foreach_stack, scope in entries:
        where = "/".join(scope + [name])
        for dep in action.get("runAfter", {}):
            if dep not in siblings:
                errors.append(f"{where}: runAfter '{dep}' is not a sibling action")
        spc = action.get("inputs", {}).get("serviceProviderConfiguration") if isinstance(action.get("inputs"), dict) else None
        if spc and spc.get("serviceProviderId") == "/serviceProviders/serviceBus" and spc["operationId"] not in SERVICE_BUS_OPERATIONS:
            errors.append(f"{where}: unknown Service Bus operationId '{spc['operationId']}'")
        for text in strings({k: v for k, v in action.items() if k not in ("actions", "else")}):
            for fn, ref in REF.findall(text):
                if fn in ("outputs", "body", "result", "actions") and ref not in all_actions:
                    errors.append(f"{where}: {fn}('{ref}') refers to an unknown action")
                elif fn == "items" and ref not in foreach_stack:
                    errors.append(f"{where}: items('{ref}') is not an enclosing Foreach")
                elif fn == "variables" and ref not in variables:
                    errors.append(f"{where}: variables('{ref}') is not initialized")
                elif fn == "parameters" and ref not in params:
                    errors.append(f"{where}: parameters('{ref}') missing from parameters.json")
        inputs = action.get("inputs")
        if action.get("type") == "Compose" and isinstance(inputs, dict) and inputs.get("type") == "com.supplier.erpstatus.v1":
            extra = set(inputs) - status_fields
            extra_data = set(inputs.get("data", {})) - status_data_fields
            if extra or extra_data:
                errors.append(f"{where}: status event has fields outside the contract: {sorted(extra | extra_data)}")
    return errors


def main():
    if len(sys.argv) != 3:
        print(__doc__)
        return 2
    root = pathlib.Path(sys.argv[1])
    schema = json.loads(pathlib.Path(sys.argv[2]).read_text(encoding="utf-8"))
    status_fields = set(schema["properties"])
    status_data_fields = set(schema["properties"]["data"]["properties"])
    params = set(json.loads((root / "parameters.json").read_text(encoding="utf-8")))
    json.loads((root / "connections.json").read_text(encoding="utf-8"))
    json.loads((root / "host.json").read_text(encoding="utf-8"))

    failed = 0
    for wf in sorted(root.glob("workflows/*/workflow.json")):
        errors = lint(wf, params, status_fields, status_data_fields)
        print(f"  {'FAIL' if errors else 'PASS'}  {wf}")
        for e in errors:
            print(f"        {e}")
        failed += bool(errors)
    return 1 if failed else 0


if __name__ == "__main__":
    sys.exit(main())
