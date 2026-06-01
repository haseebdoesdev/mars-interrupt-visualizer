# MIPS Exception & Interrupt Visualizer

A real-time CP0 monitoring tool for the [MARS 4.5](https://courses.missouristate.edu/KenVollmar/mars/) MIPS simulator. It plugs into MARS as a `MarsTool` and visualizes exception handling, privilege-level transitions, and related runtime state while your assembly program runs — without modifying the simulator.

## Overview

MARS is excellent for running MIPS programs, but it does not ship with a dedicated view of **Coprocessor 0 (CP0)** — the system control unit that handles exceptions, interrupts, and kernel/user mode. This tool fills that gap for students and instructors working through computer organization topics.

The visualizer observes CP0 register writes, PC changes, and memory accesses through MARS's public `Observer` API. All UI updates are marshalled onto the Swing Event Dispatch Thread so the simulation thread stays responsive.

## Features

### Live monitoring

- **USER / KERNEL mode banner** — animated flash on every EXL transition
- **Exception flow tracker** — six-step ribbon highlighting the active stage
- **CP0 register panel** — live hex values for STATUS ($12), CAUSE ($13), EPC ($14), and BadVAddr ($08)
- **Bit badges** — per-bit breakdown of STATUS and CAUSE fields
- **Pipeline flush animation** — illustrative IF → WB squash on exception entry

### Analytical tabs

| Tab | Description |
|-----|-------------|
| **Journal** | Event log with FAULT / INTENTIONAL / RECOVERY classification; CSV export |
| **EXL Waveform** | Oscilloscope-style square wave of EXL history |
| **Exc Histogram** | Live bar chart of exception counts by ExcCode |
| **Latency** | Handler duration measured in PC-write units (entry → `eret`) |
| **Memory Map** | Color-coded MIPS address segments with a live PC needle |
| **Stack Depth** | `$sp` history graph |
| **Stack Contents** | Visual map of stack memory |
| **Mem Heatmap** | Read/write access heatmap |
| **CPU Gauge** | Instruction throughput indicator |

### Tool controls

- **Connect to MIPS** — subscribe/unsubscribe from CP0, PC, and memory observables
- **Reset counters** — clear journal, histograms, waveforms, and related state
- **Close** — dispose the dialog and detach observers

## Requirements

- **Java 11+** to run MARS and the tool (build uses JDK 17 with `--release 11` bytecode)
- **MARS 4.5** — place `Mars.jar` in the `libs/` directory before building

Download MARS from the [official site](https://courses.missouristate.edu/KenVollmar/mars/).

## Build

```bash
# 1. Put Mars.jar in libs/
mkdir -p libs
# copy Mars.jar into libs/

# 2. Build the tool JAR
./gradlew jar
```

Output: `build/libs/mars-exception-visualizer-1.0.0.jar`

## Install in MARS

Merge the compiled classes into your MARS JAR so `ToolLoader` can discover `mars.tools.ExceptionInterruptVisualizer`:

```bash
# Copy Mars.jar as a working copy (optional but recommended)
cp libs/Mars.jar libs/Mars.with-visualizer.jar

# Merge tool classes into the JAR
jar -uf libs/Mars.with-visualizer.jar -C build/classes/java/main mars/tools/

# Run MARS
java -jar libs/Mars.with-visualizer.jar
```

Alternatively, after `./gradlew jar`, you can merge from the Gradle output:

```bash
jar -uf libs/Mars.jar -C build/classes/java/main mars/tools/
```

## Usage

1. Launch MARS with the patched JAR.
2. Open **Tools → Exception & Interrupt Visualizer**.
3. Click **Connect to MIPS**.
4. Assemble and run a MIPS program that triggers exceptions (overflow, address errors, `break`, `teq`, etc.).
5. Watch CP0 registers, mode transitions, and the journal update in real time.
6. Use **Export CSV...** on the Journal tab to save events for offline analysis.

### Recommended test setup

Use a program with a `.ktext` handler at `0x80000180` that advances EPC and returns with `eret`, for example:

```mips
.ktext 0x80000180
handler:
    mfc0  $k0, $14
    addiu $k0, $k0, 4
    mtc0  $k0, $14
    eret
```

Trigger exceptions from `.text` with instructions such as `add` (overflow), `lw` to a bad address, `break`, or `teq`.

## Architecture

```
MARS simulation thread          Event Dispatch Thread (EDT)
─────────────────────          ─────────────────────────────
execute instruction     →      update() receives notice
write CP0 / PC / memory        invokeLater(refreshGui)
                               EXL edge detection
                               repaint Swing panels
```

- Implements `MarsTool` + `Observer`
- Hosts UI in a singleton `JDialog` (avoids duplicate windows and extra `JFrame` instances)
- Detects exceptions via **EXL edge detection**: rising edge → FAULT/INTENTIONAL, falling edge → RECOVERY
- Observer-only design — no changes to MARS internals or simulated program state

## Project structure

```
mars-interrupt-visualizer/
├── build.gradle
├── settings.gradle
├── generate_report.py          # Optional: generates Project_Report_ExceptionVisualizer.docx
├── libs/
│   └── Mars.jar                # Not included — obtain separately
└── src/main/java/mars/tools/
    └── ExceptionInterruptVisualizer.java
```

## Limitations

- **Syscalls are not captured** — MARS implements syscalls as direct Java calls, bypassing CP0.
- **Pipeline animation is illustrative** — MARS executes one instruction at a time; there is no cycle-accurate pipeline.
- **Memory map uses fixed visual proportions** — segments are scaled for readability, not true 32-bit linear layout.
- Requires MARS 4.5.x; tested against the standard `MarsTool` discovery mechanism.

## Authors

COMSATS University Islamabad — Computer Organization & Assembly Language project:

- Abdul Haseeb (FA23-BCS-120)
- Adil Ashfaq (FA23-BCS-123)
- Syed Hamad Raza (FA23-BCS-119)

## License

This project is built as an educational extension for MARS. MARS itself is provided by Pete Sanderson and Ken Vollmar; refer to their distribution for MARS licensing terms.
