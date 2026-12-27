# Writing a Device Template

A template is an openHAB YAML file in `templates/` with one `modbus:generic` Thing per device and all its channels.
Users copy it to `conf/yaml/`, change the bridge UID and Thing ID, and link the channels they want.
This checklist is for people and for AI assistants that write or review a template.

## Sources

1. Use the manufacturer's Modbus documentation first. Note its name and version in the header.
2. Community lists, Home Assistant configurations and other bindings are fine as a second source; say so in the header and mark registers that nobody has verified.
   For a Home Assistant configuration, follow [Porting a Home Assistant Modbus Configuration](home-assistant-modbus.md).
3. Never guess an address, data type or scale. Leave a register out rather than invent it.

## Header

Every template starts with comments that answer:

- Device family and models, connection (TCP port, unit id, serial settings).
- Sources of the registers.
- Addressing: whether the documentation counts from 0 or 1, and which `addressing` the template uses.
- What the binding cannot do and how the template solves it (rules, a second channel, ...).
- On which device and firmware it was tested, and against what (manufacturer app, display, another binding).

Add `# yaml-language-server: $schema=../schema/template.schema.json` as the first line so that editors check the file.

## Thing

- `bridge`: a placeholder such as `modbus:tcp:heatpump`; users replace it.
- `addressing`: `0` if addresses are protocol addresses (as Home Assistant and most register tables with function codes use), `1` if the table counts registers from 1.
  A note such as "addresses are 1 based" means `addressing: 1` with the numbers from the table. Always check with one known value, e.g. the outdoor temperature on the display.
- `scanInterval`: what most values need; set faster or slower intervals on single channels.
- `maxGap`: large enough to merge neighbouring channels, small enough not to read registers that the device rejects.

## Channels

For each register:

| Data sheet says                       | Template                                                                 |
|---------------------------------------|--------------------------------------------------------------------------|
| Function 03 / holding, read-write     | `inputType: holding`, `write` only if users should change it             |
| Function 04 / input, read-only        | `inputType: input`                                                       |
| Signed / unsigned, 16 / 32 bit, float | `dataType`; two registers with low word first need `swap: word`          |
| Factor 10 or "0.1 °C"                 | `scale: 0.1`; writing uses the inverse automatically                     |
| "Value 0x8000 if not available"       | `nanValue: "0x8000"`, several values separated by commas                 |
| Counter split into kWh and MWh (or similar) | `dataType: uint32`, `registerFactor: 1000`, `swap: word` if the lower part comes first |
| Bit-coded status                      | One `contact` or `switch` per bit with `bit`              |
| Coded values (1 = Standby, 3 = Comfort) | `options: "1=Standby,3=Comfort"`                                       |
| Min / max / step for set values       | `min`, `max`, `step`                                           |
| Unit                                  | `unit`                                                      |

- Channel ids are `kebab-case` English names, labels are short English titles, `description` explains anything unusual.
- Keep the order of the data sheet; group by function with blank comment lines if it helps.

## Safety

- Make a register writable only if users need it. Registers that reset, restart, delete settings or acknowledge faults stay read-only or are left out.
- Give every writable set value `min` and `max` from the data sheet, and `step` if the device only accepts steps.
- Use `write: on-change` for values that the device stores in flash memory, to avoid needless writes.

## Fitting Check

Add `expect` to a channel that identifies the device (model or controller id), and `expectAvailable` to a value that every fitting device has (e.g. outdoor temperature).
Then the Thing status warns when the template is used on the wrong device.

## Checks Before a Pull Request

1. `python3 schema/validate.py templates/<file>.yaml` reports `OK`.
2. The Thing is `ONLINE` and its `blocks` property shows the expected requests, without block errors in the statistics channels.
3. Several values match the manufacturer's app or display, including one with `scale`, one signed value below zero if possible, and one bit.
4. Every writable channel was written once and read back.
5. The header says what was tested; a `.md` file next to the template explains setup, rules and limits if needed.
