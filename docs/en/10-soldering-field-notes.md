# Soldering field notes — what actually went wrong

*26.12.2026. Written after two failed builds: **2 × XIAO nRF52840 Sense and
3 × 402030 LiPo batteries scrapped**. Everything below is from that attempt;
the theory in [09-build-the-pendant.md](09-build-the-pendant.md) holds, these
are the practical traps.*

## Buy list fixes

- **Extra 28 AWG silicone wire, at least 1 m (red and black).** The leads that
  come on a 402030 battery are too short — you will have to extend them, and
  shortening the battery leads to reach the pad is what pulls the pad off.
  (Omi's own guide also says 28 AWG when stripping.)
- **Buy 2 spare boards.** The BAT+ pad on the XIAO is gold-plated and very
  fragile: it lifts off the board as soon as the wire is tugged.
- **Flux (soldering paste/rosin) is mandatory — not optional.** Without flux
  the BAT+ pad simply will not take solder.
- Good fine-tip temperature-controlled iron, tweezers, heat-shrink tube,
  Kapton tape, multimeter.

## Soldering rules that made the difference

1. **Keep very little solder on the iron tip.** A blob on the tip is what
   makes the joint fail and bridges neighbouring pads. Wipe the tip clean
   every time — leave a thin film, not a ball.
2. **Tin the pad first** (thin layer), **tin the wire end separately**, then
   bring them together and heat 1–2 s.
3. **BAT+ and BAT− sit right next to each other — they bridge easily.** A
   solder bridge there is a **dead short across the battery** (it gets hot
   fast). Solder **one wire, check continuity, then the second one** — never
   tin both at once.
4. **The BAT+ pad tears off if you pull the wire.** Leave 1–2 cm of slack in
   the wire, hold the wire with tweezers while soldering, never pull after.
5. Solder joint height **must stay under 1.5 mm** — the case only has 2.0 mm
   between the board and the battery.
6. After soldering:
   - battery "+" → switch outer pin → switch middle pin → BAT+ : < 1 Ω when ON
   - battery "−" → BAT− (or a GND hole) : < 1 Ω
   - **BAT+ ↔ BAT− must NOT beep** on the continuity tester
   - nothing bridges BAT+ to SWD / RST
7. Cover every joint with heat-shrink or Kapton; put Kapton between the
   battery and the back of the board.

## Failure modes seen in practice

| What happened | Result | How to avoid |
|---|---|---|
| Solder bridge between BAT+ and BAT− | battery shorted, got hot, drained | one wire at a time, measure continuity after each |
| Pulled the BAT+ pad off the board | board scrap | pre-tin wire, tweezers, 1–2 cm slack, no tugging |
| Trying to solder without flux | pad would not take solder, repeated heat → pad cooked | use flux, one clean pass |
| Re-heating a joint already soldered | pad lifted | one iron session per board; re-soldering a removed wire is usually scrap |

![Omi Triangle v1: board right edge next to the switch, 402030 battery](img/soldering-fit-20261226.jpg)

## Case: Omi Triangle v1

- **Remove the two blocks on either side of the USB-C opening** — otherwise
  the XIAO does not go in (they collide with the board's edges).
- Switch position: **the board's right edge touches the switch's left side**
  (the switch sits in the notch right next to USB-C).
- **402030 (200 mAh, 3.7 V, 0.74 Wh) fits exactly** — no room to spare; the
  battery's own leads plus extra wire must be tucked.

## Wiring recap

| From | To |
|---|---|
| battery "+" (red) | switch **outer** pin (NO or NC — whichever side is "ON") |
| switch **middle (COM)** pin | **BAT+** on the XIAO |
| battery "−" (black) | **BAT−** (or a GND hole) |
| other outer pin of the switch | unused |

Charging works only with the switch **ON** (the switch cuts the battery from
the charger when off).
