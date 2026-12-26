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
