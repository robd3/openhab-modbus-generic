# Porting a Home Assistant Modbus Configuration

Many devices already have a working configuration for the [Home Assistant Modbus integration](https://www.home-assistant.io/integrations/modbus/).
Most of its keys have a direct counterpart in this binding, mainly renamed from `snake_case` to `camelCase`.
This page lists them so that a person, or an AI assistant, can convert such a configuration into a Thing or a [device template](../templates/).

Checked against the Home Assistant documentation of December 2026.

## Structure

| Home Assistant                                             | This binding                                                         |
|------------------------------------------------------------|----------------------------------------------------------------------|
| `modbus:` list entry (hub) with `type`, `host`, `port`     | Bridge of the Modbus Binding: `modbus:tcp` or `modbus:serial`         |
| Lists by entity kind: `sensors:`, `binary_sensors:`, `switches:`, ... | One `modbus:generic` Thing per device, `channels:` keyed by channel id |
| `name`                                                     | `label`; the channel id is the name in `kebab-case`                   |
| `unique_id`                                                | Not needed, the channel id is unique within the Thing                 |
| `slave` / `device_address` per entity                      | `slave` of the Thing, or `id` of the bridge; one Thing per unit id    |
| `scan_interval` per entity (default 15 s)                  | `scanInterval` of the Thing (default 30 s), overridden per channel    |
| Every entity is one request (except `virtual_count`)       | Neighbouring channels are read in one request, see `maxGap`, `blocks` |

## Hub

| Home Assistant                         | Modbus Binding bridge                                      |
|----------------------------------------|------------------------------------------------------------|
| `type: tcp`, `host`, `port`            | `modbus:tcp` with `host`, `port`                           |
| `type: rtuovertcp`                     | `modbus:tcp` with `rtuEncoded: true`                       |
| `type: serial`, `port`, `baudrate`, `bytesize`, `parity`, `stopbits`, `method` | `modbus:serial` with `port`, `baud`, `dataBits`, `parity`, `stopBits`, `encoding` |
| `timeout` (s)                          | `connectTimeoutMillis`, `receiveTimeoutMillis` (ms)        |
| `delay` (s after connecting)           | `afterConnectionDelayMillis` (ms)                          |
| `message_wait_milliseconds`            | `timeBetweenTransactionsMillis`                            |

## Sensors and Binary Sensors

| Home Assistant          | This binding          | Notes                                                                                              |
|-------------------------|-----------------------|----------------------------------------------------------------------------------------------------|
| `address`               | `address`             | Both 0-based with the default `addressing: 0`. Write hexadecimal addresses such as `0x789A` in decimal. |
| `input_type`            | `inputType`           | Same values. Default `holding` here; Home Assistant's binary sensors default to `coil`.             |
| `data_type`             | `dataType`            | Same names. The deprecated `int`, `uint`, `float` mean `int16`, `uint16`, `float32`.                |
| `data_type: string`, `count` | `dataType: string`, `count` | `count` is the number of registers in both.                                              |
| `data_type: custom`, `structure` | none          | Split the struct into one channel per value.                                                       |
| `swap`                  | `swap`                | Same values: `none`, `byte`, `word`, `word_byte`.                                                  |
| `scale`, `offset`       | `scale`, `offset`     | Same formula: `value * scale + offset`.                                                            |
| `precision`             | `precision`           | Or a state pattern on the item.                                                                    |
| `nan_value`             | `nanValue`            | Write it as a quoted hex string, e.g. `"0x8000"`. The channel becomes `UNDEF`. This binding also takes a list, e.g. `"0x8000,0x9000"`. |
| `unit_of_measurement`   | `unitOfMeasurement`   | Makes the item a `Number:<dimension>`.                                                             |
| `device_class`          | item dimension        | `temperature` → `Temperature`, `power` → `Power`, `energy` → `Energy`, `voltage` → `ElectricPotential`, `current` → `ElectricCurrent`, `frequency` → `Frequency`, `pressure` → `Pressure`, `battery` and `humidity` → `Dimensionless`. Semantic tags go on the item. |
| `state_class`           | none                  | Decided by persistence, not by the channel.                                                         |
| `min_value`, `max_value`| none                  | Home Assistant clamps read values. This binding's `minValue` and `maxValue` limit writes instead.   |
| `zero_suppress`         | none                  | Use a transformation profile if needed.                                                            |
| `virtual_count`, `slave_count` | one channel each | Add a channel per value at consecutive addresses (one step per register of the data type).        |
| `binary_sensors:`       | `generic-contact` or `generic-switch` | Read-only. A bit inside a register needs `bit` here, Home Assistant has no equivalent. |

## Switches, Lights and Fans

All three are written the same way in Home Assistant and become a `generic-switch` here.

| Home Assistant                    | This binding                        | Notes                                                               |
|-----------------------------------|-------------------------------------|---------------------------------------------------------------------|
| `write_type: holding` / `coil`    | `inputType: holding` / `coil`, `write: always` |                                                          |
| `write_type: holdings` / `coils`  | as above, plus `writeMultiple: true` on the Thing | Function 16 or 15 instead of 6 or 5.                      |
| `command_on`, `command_off`       | `commandOn`, `commandOff`           | Same defaults, 1 and 0.                                              |
| no `verify:`                      | `write: only`                       | Home Assistant never reads such a switch, it assumes the last command. |
| `verify:` without `address`       | `verify: true`                      | The switch is read back from its own address.                        |
| `verify:` with another `address` or `input_type` | `address`/`inputType` from `verify:`, `commandAddress` from `address`, `commandType` from `write_type` | See [Different Registers for State and Command](../README.md#different-registers-for-state-and-command). |
| `verify: state_on`                | `stateOn`                           | One value here, Home Assistant also takes a list.                   |
| `verify: state_off`               | none                                | Every value except `stateOn` is `OFF`.                              |
| `verify: delay`                   | none                                | The read-back delay is fixed.                                        |

## Climates and Covers

These are composite entities in Home Assistant. Split them into channels:

- Current temperature: a read-only `generic-number` with `scale`, `offset` and `unitOfMeasurement`.
- `target_temp_register`: a `generic-number` with `write: always`. `min_temp`, `max_temp` and `temp_step` become `minValue`, `maxValue` and `step`.
- `hvac_mode_register`, `fan_mode_register`, `swing_mode_register`: a `generic-number` with `write: always`. Map the numbers to text with `options`, e.g. `options: "0=Off,1=Heat,2=Cool"` from `hvac_mode_values`.
- `hvac_onoff_register`: a `generic-switch` with `commandOn` and `commandOff` from `hvac_on_value` and `hvac_off_value`.
- Covers: a `generic-switch` with `commandOn`/`commandOff` for open and close, or a `generic-rollershutter` if the device takes a position from 0 to 100.

## Example

Home Assistant:

```yaml
modbus:
  - name: heatpump
    type: tcp
    host: 192.168.1.20
    port: 502
    sensors:
      - name: Outdoor Temperature
        slave: 1
        address: 506
        input_type: input
        data_type: int16
        scale: 0.1
        precision: 1
        nan_value: 0x8000
        unit_of_measurement: °C
        device_class: temperature
        scan_interval: 30
    switches:
      - name: SG Ready
        slave: 1
        address: 4000
        write_type: holding
        command_on: 1
        command_off: 0
        verify:
```

This binding:

```yaml
version: 1
things:
  modbus:tcp:heatpump:
    isBridge: true
    label: Heat Pump
    config: { host: 192.168.1.20, port: 502, id: 1 }
  modbus:generic:heatpump:
    bridge: modbus:tcp:heatpump
    label: Heat Pump Registers
    config: { scanInterval: 30 }
    channels:
      outdoor-temperature:
        type: generic-number
        label: Outdoor Temperature
        config: { inputType: input, address: 506, dataType: int16, scale: 0.1, precision: 1, nanValue: "0x8000", unitOfMeasurement: "°C" }
      sg-ready:
        type: generic-switch
        label: SG Ready
        config: { address: 4000, commandOn: 1, commandOff: 0, write: always, verify: true }
```

## Rules for Converting

1. Create one bridge per hub and one `modbus:generic` Thing per unit id (`slave` / `device_address`).
2. Keep the addresses, they are 0-based in both. Leave `addressing` at `0`.
3. Rename the keys by the tables above. Drop `unique_id`, `state_class` and `zero_suppress`.
4. Use the most common `scan_interval` as the Thing's `scanInterval`, and set `scanInterval` only on channels that differ.
5. Pick the channel type by entity kind: sensor → `generic-number` (or `generic-string` for `data_type: string`), binary sensor → `generic-contact`, switch, light and fan → `generic-switch`.
6. Set `write` only on channels that Home Assistant writes: `always` for switches with `verify:`, `only` for switches without it.
7. Split `custom` structs, `virtual_count` and climate entities into single channels.
8. Do not convert `min_value` and `max_value` into `minValue` and `maxValue`: they mean different things.
9. For a template, add a header comment with the source of the registers and the device it was tested on, and add `expect` or `expectAvailable` to a channel that identifies the device (see [Device Templates](../README.md#device-templates)).
