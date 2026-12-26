# Modbus Generic Binding

This extension adds a generic Modbus device to the [Modbus Binding](https://www.openhab.org/addons/bindings/modbus/).
One Thing describes a complete device: every register is a channel with its address and data type.
The binding merges neighbouring registers into as few read requests as possible and polls only channels that are linked to an item.

Highlights:

- one Thing per device instead of pollers plus one data Thing per register
- parameter names follow the Home Assistant Modbus integration, so existing register lists are easy to transfer
- automatic or manual grouping of registers into read blocks, with an individual poll interval per channel
- adaptive splitting: if a device rejects a block (illegal data address), the block is split and the split point is remembered
- scaling, offset, NaN value and units of measurement per channel
- write modes `never`, `always` and `on-change` (skips writes of values the register already holds) with optional read-back

## Supported Things

| Thing type | Description                                                           |
|------------|-----------------------------------------------------------------------|
| `generic`  | A Modbus device whose registers are defined as channels on the Thing. |

The Thing needs a `tcp` or `serial` bridge of the Modbus Binding, which holds the connection settings (host, port, baud rate, parity, ...).

## Thing Configuration

| Parameter           | Type    | Default | Description                                                                           |
|---------------------|---------|---------|---------------------------------------------------------------------------------------|
| `slave`             | integer |         | Unit ID. If empty, the ID of the bridge is used.                                      |
| `scanInterval`      | integer | 30      | Default poll interval in seconds.                                                     |
| `addressing`        | integer | 0       | `0`: protocol address (as in Home Assistant), `1`: register number from a data sheet. |
| `swap`              | text    | none    | Default byte/word order: `none`, `byte`, `word`, `word_byte`.                         |
| `blocks`            | text    | auto    | `auto`, `manual` (only channels with the same `block` are merged), `off`.             |
| `maxBlockRegisters` | integer | 120     | Maximum number of registers in one read request.                                      |
| `maxGap`            | integer | 0       | Maximum number of unused registers that may be read to join two channels.             |
| `adaptive`          | boolean | true    | Split a block that the device rejects, or that times out while other blocks answer.   |
| `maxTries`          | integer | 3       | Tries per request.                                                                    |

## Channels

The user adds one channel for each value of the device.
The channel type defines the item type:

| Channel type      | Item type | Description                                                  |
|-------------------|-----------|--------------------------------------------------------------|
| `generic-number`  | Number    | Numeric value; `Number:<dimension>` if a unit is configured. |
| `generic-switch`  | Switch    | Non-zero value or set bit is `ON`.                           |
| `generic-contact` | Contact   | Non-zero value or set bit is `OPEN`.                         |
| `generic-string`  | String    | Text from `count` registers (ASCII).                         |

In a file, a channel can also be declared with one of these item types instead of the channel type, see the [YAML example](#yaml-file).

All channel types share these parameters:

| Parameter           | Type    | Default | Description                                                                                                          |
|---------------------|---------|---------|----------------------------------------------------------------------------------------------------------------------|
| `inputType`         | text    | holding | Register table: `holding`, `input`, `coil`, `discrete_input`.                                                        |
| `address`           | integer |         | Register address (required), interpreted according to `addressing`.                                                  |
| `dataType`          | text    | int16   | `int8`, `uint8`, `int16`, `uint16`, `int32`, `uint32`, `int64`, `uint64`, `float16`, `float32`, `float64`, `string`. |
| `swap`              | text    |         | Overrides the Thing's `swap`.                                                                                        |
| `scale`             | decimal | 1       | Factor applied to the raw value.                                                                                     |
| `offset`            | decimal | 0       | Added after scaling.                                                                                                 |
| `precision`         | integer |         | Number of decimals.                                                                                                  |
| `nanValue`          | text    |         | Raw value that means "no value", e.g. `0x8000`; the channel becomes `UNDEF`. With `bit`, the value of these bits.    |
| `unitOfMeasurement` | text    |         | Unit of the value, e.g. `W`, `kWh`, `°C`, `%`.                                                                       |
| `count`             | integer |         | Number of registers for `string`, at most 125.                                                                       |
| `bit`               | integer |         | Lowest bit that the channel uses, `0` is the least significant bit. If empty, the channel uses the whole value.      |
| `bitLength`         | integer | 1       | Number of bits starting at `bit`, an unsigned number.                                                                |
| `scanInterval`      | integer |         | Poll interval in seconds; overrides the Thing's value.                                                               |
| `write`             | text    | never   | `never`, `always`, `on-change`.                                                                                      |
| `verify`            | boolean | false   | Read the register again after a write.                                                                               |
| `block`             | text    |         | Name of a read block. Channels with the same name are read together, `none` reads the channel alone.                 |

### Parts of a Register

Devices often pack several values into one register, for example status flags, or a year and a month.
`bit` and `bitLength` select one of them, on every channel type and with any integer `dataType`:

| Content                         | `bit` | `bitLength` |
|---------------------------------|-------|-------------|
| a flag in bit 3                 | 3     |             |
| an operating mode in bits 12-15 | 12    | 4           |
| the high byte                   | 8     | 8           |
| the low byte                    | 0     | 8           |

### Writing

A channel is writable if `write` is `always` or `on-change`, and `inputType` is `holding` or `coil`.
With `on-change`, the binding reads the channel just before writing and does not write a value that the device already holds.

Modbus can only write complete registers.
If a channel uses a part of a register (`bit`, or `dataType` `int8` and `uint8`), the binding also reads the register just before writing and keeps all other bits.
If that read fails, nothing is written.
If a command is not written, because it does not fit the channel or the request failed, the channel shows the last value read from the device again.
Writes of a Thing are sent one after the other, so channels that share a register can be commanded at the same time.
A change that the device or another Modbus client makes between that read and the write is lost.

### Statistics

Every new Thing has these channels, they are updated once a minute.
The numbers count from the start of the Thing.

| Channel          | Item type | Description                                                                      |
|------------------|-----------|----------------------------------------------------------------------------------|
| `reads`          | Number    | Successful read requests.                                                        |
| `read-errors`    | Number    | Failed read requests.                                                            |
| `writes`         | Number    | Successful write requests.                                                       |
| `writes-skipped` | Number    | Writes that were not sent because the device already held the value.             |
| `write-errors`   | Number    | Commands that could not be written.                                              |
| `block-errors`   | String    | Failed and total requests with the last error of each read block that has failed. |

The Thing properties `blocks`, `requestsPerMinute` and `splitPoints` show how the channels were grouped into read requests.

## Full Example

### Thing File

```java
Bridge modbus:tcp:battery "Battery" [ host="192.168.1.50", port=502, id=1 ] {
    Thing generic device "Battery Registers" [ scanInterval=30, maxGap=4 ] {
        Channels:
            Type generic-number : soc "SOC" [ address=32104, dataType="uint16", unitOfMeasurement="%" ]
            Type generic-number : power "Battery Power" [ address=32202, dataType="int32", unitOfMeasurement="W", scanInterval=10 ]
            Type generic-number : internal-temperature "Temperature" [ address=35000, dataType="int16", scale=0.1, unitOfMeasurement="°C" ]
            Type generic-switch : schedule-enable "Schedule Enable" [ address=43104, dataType="uint16", write="on-change" ]
            Type generic-string : device-name "Device Name" [ address=31000, dataType="string", count=10 ]
    }
}
```

### YAML File

The same device, with the standard `itemType` and `itemDimension` of openHAB instead of a channel type.
`itemDimension` must fit `unitOfMeasurement`.

```yaml
version: 1
things:
  modbus:tcp:battery:
    isBridge: true
    label: Battery
    config:
      host: 192.168.1.50
      port: 502
      id: 1
  modbus:generic:battery:device:
    bridge: modbus:tcp:battery
    label: Battery Registers
    config:
      scanInterval: 30
      maxGap: 4
    channels:
      soc:
        itemType: Number
        itemDimension: Dimensionless
        config: { address: 32104, dataType: uint16, unitOfMeasurement: "%" }
      power:
        itemType: Number
        itemDimension: Power
        config: { address: 32202, dataType: int32, unitOfMeasurement: W, scanInterval: 10 }
      schedule-enable:
        itemType: Switch
        config: { address: 43104, dataType: uint16, write: on-change }
```

### Item File

```java
Number:Dimensionless Battery_SOC   "SOC [%d %%]"   { channel="modbus:generic:battery:device:soc" }
Number:Power         Battery_Power "Power [%d W]"  { channel="modbus:generic:battery:device:power" }
Switch               Battery_Sched "Schedule"      { channel="modbus:generic:battery:device:schedule-enable" }
```
