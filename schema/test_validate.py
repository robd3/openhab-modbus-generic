"""Regression tests for the Thing UIDs used in Generic YAML configurations."""

from copy import deepcopy
import json
from pathlib import Path
import re
import unittest

import jsonschema
import yaml

ROOT = Path(__file__).resolve().parents[1]
SCHEMA = json.loads((ROOT / "schema/template.schema.json").read_text(encoding="utf-8"))


class TemplateSchemaTest(unittest.TestCase):
    def setUp(self):
        readme = (ROOT / "README.md").read_text(encoding="utf-8")
        blocks = re.findall(r"^```yaml\n(version: .*?)^```$", readme, re.MULTILINE | re.DOTALL)
        self.examples = [yaml.safe_load(block) for block in blocks]
        self.validator = jsonschema.Draft202012Validator(SCHEMA)

    def test_readme_configurations(self):
        self.assertTrue(self.examples, "Expected at least one full YAML example in README.md")
        for example in self.examples:
            with self.subTest(things=list(example["things"])):
                self.validator.validate(example)

    def test_typed_hex_requires_a_transform(self):
        uid = "modbus:generic:plant:tank"
        example = deepcopy(next(
            doc for doc in self.examples if "nearlyFull" in doc["things"].get(uid, {}).get("channels", {})
        ))
        channel = example["things"][uid]["channels"]["nearlyFull"]
        config = channel["config"]
        expression = config.pop("readTransform")
        self.assertIn("  ∩  ", expression)
        for key in ("itemType", "type"):
            for kind in ("Switch", "Contact", "Dimmer", "Rollershutter", "Number", "String"):
                with self.subTest(key=key, kind=kind):
                    channel.clear()
                    channel[key] = kind if key == "itemType" else kind.lower()
                    channel["config"] = config
                    self.assertEqual(self.validator.is_valid(example), kind == "String")
                    channel["config"] = {**config, "readTransform": expression}
                    self.validator.validate(example)

    def test_sunspec_read_transform(self):
        readme = (ROOT / "README.md").read_text(encoding="utf-8")
        snippet = re.search(r"^```yaml\n(phase-a-power:.*?)^```$", readme, re.MULTILINE | re.DOTALL)
        channel = yaml.safe_load(snippet.group(1))["phase-a-power"]
        config = channel["config"]
        self.assertIn("  ∩  ", config["readTransform"])
        uid = "modbus:generic:battery:device"
        example = deepcopy(next(doc for doc in self.examples if uid in doc["things"]))
        example["things"][uid]["channels"]["power"] = channel
        self.validator.validate(example)
        for change in ({"count": 2}, {"write": "always"}, {"address": "1,"}, {"dataType": "int16"},
                       {"address": 1}, {"inputType": "coil"}):
            with self.subTest(change=change):
                channel["config"] = {**config, **change}
                self.assertFalse(self.validator.is_valid(example))

    def test_address_list_types_and_widths(self):
        uid = "modbus:generic:battery:device"
        example = deepcopy(next(doc for doc in self.examples if uid in doc["things"]))
        readme = (ROOT / "README.md").read_text(encoding="utf-8")
        snippet = re.search(r"^```yaml\n(split-value:.*?)^```$", readme, re.MULTILINE | re.DOTALL)
        channel = yaml.safe_load(snippet.group(1))["split-value"]
        example["things"][uid]["channels"]["split-value"] = channel
        self.validator.validate(example)
        config = channel["config"]
        for kind in ("int32", "uint32", "float32", "int64", "uint64", "float64", "string"):
            with self.subTest(kind=kind):
                address = "4,1,3,2" if kind.endswith("64") else "4,1"
                channel["config"] = {**config, "dataType": kind, "address": address, "skipGaps": False}
                self.validator.validate(example)
        for change in ({"address": "1,2,3"}, {"dataType": "int64"}, {"dataType": "int16"},
                       {"count": 2}, {"inputType": "coil"}, {"write": "always"}, {"readTransform": "JS:|input"}):
            with self.subTest(change=change):
                channel["config"] = {**config, **change}
                self.assertFalse(self.validator.is_valid(example))

    def test_skip_gaps_example(self):
        readme = (ROOT / "README.md").read_text(encoding="utf-8")
        for name in ("measurements", "house-power"):
            with self.subTest(channel=name):
                snippet = re.search(rf"^```yaml\n({name}:.*?)^```$", readme, re.MULTILINE | re.DOTALL)
                channel = yaml.safe_load(snippet.group(1))[name]
                uid = "modbus:generic:battery:device"
                example = deepcopy(next(doc for doc in self.examples if uid in doc["things"]))
                example["things"][uid]["channels"][name] = channel
                self.validator.validate(example)
                config = channel["config"]
                self.assertIn("  ∩  ", config["readTransform"])
                for change in ({"address": 0, "count": 5}, {"block": "named"}, {"skipGaps": "true"}):
                    with self.subTest(change=change):
                        channel["config"] = {**config, **change}
                        self.assertFalse(self.validator.is_valid(example))

    def test_invalid_channel_parameter_in_both_uid_forms(self):
        # Keep the TCP bridge in the example. Only Generic Things use the channel schema.
        qualified = "modbus:generic:battery:device"
        battery = next(doc for doc in self.examples if qualified in doc["things"])
        for uid in (qualified, "modbus:generic:device"):
            with self.subTest(uid=uid):
                example = deepcopy(battery)
                device = example["things"].pop(qualified)
                example["things"][uid] = device
                config = device["channels"]["power"]["config"]
                self.validator.validate(example)
                config["scanIntervall"] = config.pop("scanInterval")
                paths = [list(error.path) for error in self.validator.iter_errors(example)]
                self.assertEqual(paths, [["things", uid, "channels", "power", "config"]])


if __name__ == "__main__":
    unittest.main()
