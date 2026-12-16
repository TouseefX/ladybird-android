/*
 * Copyright (c) 2026-present, the Ladybird developers.
 *
 * SPDX-License-Identifier: BSD-2-Clause
 */

//! The ARMv7 (armeabi-v7a) textual assembly backend.
//!
//! ARMv7 has 16 general registers of 32 bits, of which r4-r11 are callee-saved and r0-r3, r12
//! and lr are caller-saved, plus sixteen double-precision VFP registers (d0-d15, s0-s31), of
//! which d0-d7 are caller-saved under the ARM procedure call standard. The interpreter's
//! pinned state therefore lives in r4-r11 and sp, the allocator's temporaries are r0-r3 and
//! r12, and the u64 the interpreter's values are made of takes a pair of registers wherever a
//! 64-bit operation needs one.
//!
//! The backend is a work in progress: the opcode set and the emission of each operation are
//! being added operation family by operation family, and every operation that has no ARM
//! encoding yet panics with "not implemented" when selected, so a build that reaches one fails
//! loudly instead of emitting wrong code.

use super::description::OperandKind::{Label as L};
use super::emitter::SimpleInstruction;
use super::ir::MachineOperand as Operand;
use super::machine_verify::{define_machine_opcodes, operands_match};
use super::registers::arm as registers;
use crate::{Architecture, CompileOptions};

pub(crate) mod finalize;

define_machine_opcodes! {
    Operand, operands;
    encoding (immediate, shift_fits) {}
    [Pseudo] => Self::Pseudo => any;
    [Label] => Self::Label => [[L]];
    [UndefinedInstruction] => Self::UndefinedInstruction => [[]];
}

impl Opcode {
    /// Chooses the ARM encoding of a semantic operation. Every operation family gets its arm
    /// here as it is implemented; anything not yet encoded panics rather than picking a wrong
    /// instruction.
    pub(crate) fn select(operation: super::description::Operation) -> Self {
        let _ = operation;
        unimplemented!("the ARMv7 encoding of this operation is not implemented yet")
    }

    pub(crate) fn select_for_operands(
        operation: super::description::Operation,
        _operands: &[super::ir::Operand],
    ) -> Self {
        let _ = operation;
        unimplemented!("the ARMv7 encoding of this operation is not implemented yet")
    }

    pub(crate) fn is_pseudo(self) -> bool {
        matches!(self, Self::Pseudo)
    }
}

pub(crate) fn generate(program: &super::ir::MachineProgram, options: &CompileOptions) -> String {
    assert_eq!(program.target, options.target);
    assert_eq!(program.target.architecture, Architecture::Arm);
    unimplemented!("the ARMv7 assembly emitter is not implemented yet")
}
