# Stiebel Eltron WPM (WPM3, WPM3i, WPMsystem) with the Modbus Generic Binding

Template for Stiebel Eltron heat pumps with a WPM controller and an ISG (Internet Service Gateway) on Modbus TCP.
It covers the registers of the openHAB Stiebel Eltron binding (thing type `stiebeleltron-heatpump-allwpm`) for one heat pump.

| File                     | Content                                                     |
|--------------------------|-------------------------------------------------------------|
| `stiebel-eltron-wpm.yaml` | Thing with 57 channels                                      |
| `stiebel-eltron-wpm.js`   | Rules for the energy totals and SG Ready (JavaScript Scripting) |

## Setup

1. A Modbus TCP bridge to the ISG: port 502, unit id 1. Change `bridge` in the YAML file to its UID.
2. Copy `stiebel-eltron-wpm.yaml` to `conf/things/` (or create the Thing and its channels in the UI with the same settings).
3. Create items for the channels you need. The rules expect the item names `WPgen_<channel id with _ instead of ->`, e.g. `WPgen_production_heat_total_kwh`, and these items without channel:

   ```java
   Number:Energy WPgen_production_heat_total       "Heat total [%.0f kWh]"
   Number:Energy WPgen_production_water_total      "Hot water heat total [%.0f kWh]"
   Number:Energy WPgen_production_nhz_heat_total   "Booster heat for heating total [%.0f kWh]"
   Number:Energy WPgen_production_nhz_water_total  "Booster heat for hot water total [%.0f kWh]"
   Number:Energy WPgen_consumption_heat_total      "Consumption heating total [%.0f kWh]"
   Number:Energy WPgen_consumption_water_total     "Consumption hot water total [%.0f kWh]"
   Number        WPgen_sg_ready_input_lines        "SG Ready state [%d]"
   ```

4. Copy `stiebel-eltron-wpm.js` to `conf/automation/js/`. To use other item names, change the prefix `P` at its top.

## Does the Template Fit?

The Thing status warns ("The device template may not fit: …") if

- the controller id (register 5001) is not 390 (WPM3), 391 (WPM3i) or 449 (WPMsystem), or
- the device has no outdoor temperature.

Older controllers (WPM 2, WPMi) use other registers; use a template for them instead.

## What the Rules Do

| Stiebel Eltron binding                | Here                                                                                                 |
|---------------------------------------|------------------------------------------------------------------------------------------------------|
| Energy totals in one channel          | Two channels (`…-kwh` 0..999 and `…-mwh`); the rule posts their sum to `WPgen_<name>` in kWh.        |
| `sg-ready-input-lines` (read)         | The rule shows -1 (no lines), 0 (SG Ready off) or 1..4 from `sg-ready-on-off-switch` and the two lines. |
| `sg-ready-input-lines` (command 1..4) | The rule writes the two lines 4001/4002. Other values are refused.                                   |

The rules also calculate once when they are loaded, because unchanged values are posted again only every 10 minutes.

## Other Differences

- **Missing values:** registers that read 0x8000 become `UNDEF` (`nanValue`), also the booster heater stages, which are bits of register 2502.
- **Optional parts:** the Stiebel Eltron binding checks which parts (FE7, FEK, cooling, solar, heat pumps 1–6) exist. Here you leave out the channels you do not have; channels the device does not fill show `UNDEF`.
- **Reset and ISG restart** (registers 1519, 1520) are not in the template on purpose.
- **hc1-temperature-setpoint:** some controllers fill only register 508 (`hc1-temperature-setpoint-alt`) instead of 509.
- **Settings** (`operating-mode`, `hc1-comfort-temperature`, …) are writable with `write: always`.

## Test

On a WPL 09 ICS classic with WPMsystem and ISG web, the Thing ran next to the Stiebel Eltron binding on the same bridge:
all 44 compared values were equal (temperatures, pressure, flow rate, settings, state bits, energy, totals from the rule, SG Ready).
Writing an unchanged hot water set point twice: 2 writes, 0 errors. 7 read requests every 30 s, no read errors.
