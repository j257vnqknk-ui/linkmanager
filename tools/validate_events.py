#!/usr/bin/env python3
"""Validate event JSON files against the canonical contracts.

Usage: validate_events.py <schema.json> <event.json> [<event.json> ...]
"""
import json
import sys

from jsonschema import Draft202012Validator, FormatChecker


def main() -> int:
    if len(sys.argv) < 3:
        print(__doc__)
        return 2
    with open(sys.argv[1], encoding="utf-8") as f:
        schema = json.load(f)
    Draft202012Validator.check_schema(schema)
    validator = Draft202012Validator(schema, format_checker=FormatChecker())
    failed = 0
    for path in sys.argv[2:]:
        with open(path, encoding="utf-8") as f:
            doc = json.load(f)
        errors = sorted(validator.iter_errors(doc), key=lambda e: list(e.path))
        if errors:
            failed += 1
            print(f"  FAIL  {path}")
            for e in errors:
                print(f"        {'/'.join(map(str, e.path)) or '<root>'}: {e.message}")
        else:
            print(f"  PASS  {path}")
    return 1 if failed else 0


if __name__ == "__main__":
    sys.exit(main())
