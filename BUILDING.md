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

## Modbus TCP and serial RTU integration tests

The `integration-tests` CI job runs the binding with the official openHAB 5.3.0 runtime.
It uses native YAML, volatile storage, a loopback TCP device and a virtual serial bus.
Each serial JUnit test creates a private pseudo-terminal through JNA and closes it during teardown.
The openHAB serial bridge opens one end and a Java simulator answers as units 3 and 7 on the other.
The tests cover two ways to address the units on one port. One bridge supplies a default ID with a per-device override, or each unit inherits its own bridge's ID.
In both cases the units share a register address. The simulator checks the RTU CRC, read requests and exact writes.
An outage test makes unit 7 stop responding while unit 3 continues to accept commands, then checks that unit 7 resumes polling and accepts a write.
No serial hardware or external simulator is required.
The standalone Maven build still runs only the unit tests.

Use Java 21 and Maven on Linux or macOS with pseudo-terminal support.
In a prepared openHAB integration test module, Maven `verify` runs the serial tests directly.
No port environment variable or separate peer process is needed.
For this standalone repository, the Python 3 helper prepares the openHAB module and checks the JUnit reports.
From the Generic repository root, run the following commands.

```sh
git clone --depth 1 --branch 5.3.0 https://github.com/openhab/openhab-addons.git ../openhab-addons-5.3
python3 itests/run.py ../openhab-addons-5.3
```

The runner installs the local Generic bundle in the Maven repository and builds three Bnd indexes in the release checkout.
It runs the test module in a temporary directory under `itests/` and checks that every test class ran.
