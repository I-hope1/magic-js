# p39: C2 disassembly of hope.magic.gen.MagicJSFunction_103::call0 (OFF vs ON)

hsdis: built from jdk17u standalone Makefile + binutils 2.42 (patched for the
2.40+ `init_disassemble_info` styled-printf API); installed as
/tmp/jdk21-asm/lib/hsdis-aarch64.so (canonical aarch64 name).

Base flags: -XX:+UnlockExperimentalVMOptions -XX:+UseZGC -XX:+ZGenerational
            -Xms2g -Xmx8g -Dmagic.runtime.tuned=1
Print flags: -XX:+UnlockDiagnosticVMOptions
             -XX:CompileCommand=PrintAssembly,hope.magic.gen.MagicJSFunction_103::call0
             -XX:CompileCommand=PrintInlining,hope.magic.gen.MagicJSFunction_103::call0

| metric                          | OFF (off.out) | ON (on.out) |
|---------------------------------|---------------|-------------|
| chosen compile                  | c2 id 2107, level 4, non-OSR | c2 id 1921, level 4, non-OSR |
| bytecode bytes                  | 63            | 63          |
| main code bytes                 | 3792          | 3760        |
| total AArch64 instructions      | 948           | 940         |
| loads (ldr/ldp/ldrsb/...)       | 108           | 118         |
| stores (str/stp/...)            | 151           | 119         |
| compares (cmp/tst)              | 38            | 26          |
| conditional branches (incl cbz/tbz) | 56        | 62          |
| unconditional b                 | 30            | 43          |
| bl                              | 48            | 51          |
| blr                             | 20            | 17          |
| nop (padding)                   | 49            | 53          |
| ret                             | 1             | 1           |
| JSShape oop constant loads      | 6             | 0           |
| implicit-exception sites        | 12            | 13          |
| instructions inside a loop      | 0 (none)      | 0 (none)    |
| instrs before epilogue ret      | 323           | 399         |
| instrs after ret (trap/deopt)   | 625           | 541         |

Reproducibility (3 runs each): ON 940/940/940 instructions (main code 3760,
identical counts every run); OFF 948/950/1326 (main code 3792/3800/5304, the
third run inlined more callees). OFF/ON deltas are therefore partly profile
variance in *which* MagicJSFunction_NN::call0 callees got inlined; the clean
signal is the JSShape oop materialization count (6 vs 0).

Loop analysis: no backward branch forms an iteration loop. 28 (OFF) / 32 (ON)
backward branches exist, but the only strongly-connected component spans
928/948 (97.9%) instructions because deopt/slow-path blocks at the tail branch
back into the body; every in-body backedge lands on a slow-path block (register
spill + runtime call) or its continuation. The hot iteration lives in the
benchmark harness (12000 x bench.run()), not in call0.
