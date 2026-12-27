# Building and Installing

Prototype, not yet part of openHAB. Tested with openHAB 5.3.0.RC1.

## Standalone build

```bash
mvn -f pom-local.xml package
```

The jar is written to `target/`. Copy it to the `addons` folder of your openHAB installation.
The Modbus binding (`org.openhab.binding.modbus`) must be installed.
After replacing the jar of a running installation, restart the bundle (`bundle:restart <id>` in the Karaf console).

## Inside openhab-addons

Copy the repository content to `bundles/org.openhab.binding.modbus.generic/` of an
[openhab-addons](https://github.com/openhab/openhab-addons) checkout. There `pom.xml` (reactor parent) is used.
`LICENSE`, `BUILDING.md`, `pom-local.xml` and `templates/` are not needed there.

A pull request also needs the bundle in these files, next to the other `modbus` extensions:

- `bundles/pom.xml`
- `bom/openhab-addons/pom.xml`
- `features/openhab-addons/src/main/resources/footer.xml`
- `CODEOWNERS`

## Code style and checks

GitHub Actions (`.github/workflows/build.yml`) builds the binding inside a current openhab-addons checkout on every push and pull request:
spotless, default translations, compile, tests and static analysis (SAT, report as build artifact).

To fix the code style locally, run inside the openhab-addons copy of the bundle (see above):

```bash
mvn spotless:apply
mvn i18n:generate-default-translations
```

`pom-local.xml` has no spotless configuration; it only builds the jar.

## Device templates

`templates/` holds YAML device definitions (one Thing per device) that can be copied to `conf/yaml/` and adapted (bridge UID, Thing ID).

## Optional Modbus TCP integration tests

The standalone build and CI skip the tests in `itests/`.
These tests use the openHAB 5.3.0 runtime, native YAML, volatile storage and an ephemeral loopback port.
Use Java 21 and the same Maven repository for all commands.
The test module is pinned to the 5.3.0-SNAPSHOT reactor in [ssalonen/openhab-addons at `0cf0ce8f5d`](https://github.com/ssalonen/openhab-addons/tree/0cf0ce8f5df998f0e59719296155bdde73a387ed).
Set `ADDONS` to the root of that checkout.
Use a fresh destination for the test module on each branch.
The included Bnd settings come from the [5.3.0 test runtime](https://github.com/openhab/openhab-addons/blob/5.3.0/itests/itest-common.bndrun).

```sh
mvn -B -f pom-local.xml install
cp -R itests "$ADDONS/itests/org.openhab.binding.modbus.generic.tests"
cd "$ADDONS"
mvn -B -Dohc.version=5.3.0 -pl bom/runtime-index,bom/test-index,bom/openhab-core-index -am verify
cd itests/org.openhab.binding.modbus.generic.tests
mvn -B -Dohc.version=5.3.0 verify
```

Check the test count and results under `target/test-reports/itest/`.
