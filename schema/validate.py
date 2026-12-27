#!/usr/bin/env python3
"""Checks YAML device templates against template.schema.json, and the schema against config.xml.

Usage: python3 schema/validate.py [file.yaml ...]   (default: templates/*.yaml)
Needs: pip install jsonschema pyyaml
"""
import glob
import json
import os
import sys
import xml.etree.ElementTree as ET

import jsonschema
import yaml

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
SCHEMA = os.path.join(ROOT, "schema", "template.schema.json")
CONFIG = os.path.join(ROOT, "src", "main", "resources", "OH-INF", "config", "config.xml")


def config_parameters():
    """Parameter names of the Thing, register channel and timestamp channel in config.xml."""
    result = {}
    for desc in ET.parse(CONFIG).getroot().iter():
        if desc.tag.endswith("config-description"):
            result[desc.get("uri")] = {p.get("name") for p in desc.iter() if p.tag.endswith("parameter")}
    return result


def schema_parameters(schema):
    thing = schema["properties"]["things"]["patternProperties"]["^modbus:generic:"]
    channel = thing["properties"]["channels"]["additionalProperties"]["allOf"][0]
    return {
        "thing-type:modbus:generic": set(thing["properties"]["config"]["properties"]),
        "channel-type:modbus:generic-register": set(channel["else"]["properties"]["config"]["properties"]),
        "channel-type:modbus:generic-timestamp": set(channel["then"]["properties"]["config"]["properties"]),
    }


def main():
    schema = json.load(open(SCHEMA, encoding="utf-8"))
    errors = 0
    actual = config_parameters()
    for uri, names in schema_parameters(schema).items():
        missing, extra = actual.get(uri, set()) - names, names - actual.get(uri, set())
        if missing or extra:
            errors += 1
            print(f"schema and config.xml differ for {uri}: missing {sorted(missing)}, unknown {sorted(extra)}")
    validator = jsonschema.Draft202012Validator(schema)
    files = sys.argv[1:] or sorted(glob.glob(os.path.join(ROOT, "templates", "*.yaml")))
    for f in files:
        found = list(validator.iter_errors(yaml.safe_load(open(f, encoding="utf-8"))))
        for e in found:
            print(f"{f}: {'/'.join(map(str, e.path))}: {e.message}")
        print(f"{f}: {'OK' if not found else str(len(found)) + ' errors'}")
        errors += len(found)
    return 1 if errors else 0


if __name__ == "__main__":
    sys.exit(main())
