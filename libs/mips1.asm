# ============================================================
# demo.asm  —  Full feature demo for Exception Visualizer
# Has a real .ktext handler so execution CONTINUES after each
# exception instead of stopping.
# ============================================================

# ==== EXCEPTION HANDLER (must be first) =====================
.ktext 0x80000180
handler:
    # $k0 and $k1 are reserved for kernel use - safe to use here
    mfc0  $k0, $14          # $k0 = EPC (address of faulting instruction)
    addiu $k0, $k0, 4       # advance past it
    mtc0  $k0, $14          # write back to EPC
    eret                    # clear EXL, jump to EPC -> resumes program

# ==== USER PROGRAM ==========================================
.data
msg1:  .asciiz "=== Exception Visualizer Demo ===\n"
msg2:  .asciiz "[1] Arithmetic overflow\n"
msg3:  .asciiz "[2] Address error (bad load)\n"
msg4:  .asciiz "[3] Breakpoint\n"
msg5:  .asciiz "[4] Trap\n"
msg6:  .asciiz "[5] Overflow x3 (watch histogram)\n"
msg7:  .asciiz "All done! Check every tab.\n"

.text
.globl main
main:
    li   $v0, 4
    la   $a0, msg1
    syscall

    # ---- [1] Overflow ----
    li   $v0, 4
    la   $a0, msg2
    syscall
    li   $t0, 0x7FFFFFFF
    add  $t0, $t0, $t0        # FAULT: overflow  -> handler runs, eret, continues here
    nop

    # ---- [2] Address error ----
    li   $v0, 4
    la   $a0, msg3
    syscall
    li   $t1, 0x00000003      # misaligned address
    lw   $t2, 0($t1)          # FAULT: ADEL -> handler runs, continues
    nop

    # ---- [3] Breakpoint ----
    li   $v0, 4
    la   $a0, msg4
    syscall
    break 0                   # INTENTIONAL -> handler runs, continues
    nop

    # ---- [4] Trap ----
    li   $v0, 4
    la   $a0, msg5
    syscall
    li   $t3, 7
    teq  $t3, $t3             # FAULT: trap (equal) -> handler runs, continues
    nop

    # ---- [5] Three more overflows ----
    li   $v0, 4
    la   $a0, msg6
    syscall
    li   $t0, 0x7FFFFFFF
    add  $t0, $t0, $t0        # overflow #2
    nop
    li   $t0, 0x7FFFFFFF
    add  $t0, $t0, $t0        # overflow #3
    nop
    li   $t0, 0x7FFFFFFF
    add  $t0, $t0, $t0        # overflow #4
    nop
    # ---- [6] Stack demo ----
    jal  stack_demo
    nop

stack_demo:
    addiu $sp, $sp, -24
    sw    $ra, 20($sp)
    sw    $s0, 16($sp)
    sw    $s1, 12($sp)
    li    $s0, 111
    li    $s1, 222
    sw    $s0, 8($sp)
    sw    $s1, 4($sp)
    li    $t0, 333
    sw    $t0, 0($sp)

    jal   nested_stack_demo
    nop

    lw    $ra, 20($sp)
    lw    $s0, 16($sp)
    lw    $s1, 12($sp)
    addiu $sp, $sp, 24
    jr    $ra
    nop

nested_stack_demo:
    addiu $sp, $sp, -16
    sw    $ra, 12($sp)
    li    $t1, 444
    li    $t2, 555
    sw    $t1, 8($sp)
    sw    $t2, 4($sp)
    li    $t3, 666
    sw    $t3, 0($sp)

    lw    $ra, 12($sp)
    addiu $sp, $sp, 16
    jr    $ra
    nop
    # ---- Done ----
    li   $v0, 4
    la   $a0, msg7
    syscall
    li   $v0, 10
    syscall
