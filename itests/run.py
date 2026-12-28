"""Run the Generic bundle in the released openHAB integration test runtime."""

import argparse
import os
from pathlib import Path
import shutil
import subprocess
import tempfile
import xml.etree.ElementTree as ET

from rtu import virtual_bus


def maven(directory, *args, env=None):
    subprocess.run(["mvn", "-B", "-ntp", *args], cwd=directory, env=env, check=True)


def check_results(module):
    # Bnd can exit successfully without finding the test fragment.
    reports = module / "target/test-reports/itest"
    cases = [case for report in reports.glob("TEST-*.xml")
             for case in ET.parse(report).iter("testcase")]
    expected = {p.stem for p in (module / "src").rglob("*Test.java")}
    executed = {case.get("classname", "").split(".")[-1] for case in cases}
    if not cases or expected - executed:
        raise SystemExit(f"Missing integration tests: {sorted(expected - executed)}")
    for case in cases:
        if any(case.find(tag) is not None for tag in ("failure", "error", "skipped")):
            raise SystemExit(f"Integration test did not pass: {case.get('name')}")
        print(f"PASS {case.get('classname')}.{case.get('name')}")
    print(f"Integration tests passed: {len(cases)}")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("addons", type=Path, help="openhab/openhab-addons 5.3.0 checkout")
    addons = parser.parse_args().addons.resolve()
    here = Path(__file__).resolve().parent
    maven(here.parent, "-f", "pom-local.xml", "-Doh.version=5.3.0", "-DskipTests", "clean", "install")
    # Build just the three repositories referenced by itest-common.bndrun.
    # The release process reformats the upstream POMs. Skip Spotless only for those POMs.
    for index in ("runtime-index", "test-index", "openhab-core-index"):
        maven(addons / "bom" / index, "-Dspotless.check.skip=true", "package")

    with tempfile.TemporaryDirectory(dir=addons / "itests", prefix="generic-") as directory:
        module = Path(directory)
        for name in ("pom.xml", "itest.bndrun"):
            shutil.copy(here / name, module)
        shutil.copytree(here / "src", module / "src")
        with virtual_bus() as port:
            maven(module, "-DskipChecks", "-Dmarkdownlint.skip=true", "verify",
                  env={**os.environ, "GENERIC_RTU_PORT": port})
        check_results(module)


if __name__ == "__main__":
    main()
