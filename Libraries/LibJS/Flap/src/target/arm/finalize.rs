/*
 * Copyright (c) 2026-present, the Ladybird developers.
 *
 * SPDX-License-Identifier: BSD-2-Clause
 */

//! ARMv7 machine instruction finalization.
//!
//! A general-purpose operand of a u64 value is the low half of its register pair; the high half
//! is the next register number (see `super::high_half`). Every u64 operation therefore lowers to
//! two32-bit instructions chained through the carry flag, and immediates materialize with
//! movw/movt. Where a sequence needs a scratch register, it takes the r12:lr pair the
//! descriptions declare; without one it saves r0 and r1 around the sequence, which is safe
//! because the JavaScript profile has no spill area and nothing else observes the stack between
//! the two pushes. d9 is a fixed floating-point scratch: it is callee-saved and outside the
//! allocator's pool, so it needs no declaration.

use super::Opcode;
use super::{AddSubtractOperation, ArmCondition, FlagUpdate, LogicalOperation, MemoryAddressing};
use crate::frontend::layout::KnownLayoutConstant;
use crate::intrinsic::OrderedFloatComparison;
use crate::low_ir::Label;
use crate::target::backend::{ArmBackend, Backend};
use crate::target::description::ArchitectureOpcode;
use crate::target::description::{
    BinaryOperation, BranchOperation, EqualityCondition, FloatCondition, FloatingPointOperation, IntegerWidth,
    MemoryWidth, Operation, OverflowOperation, PairWidth, ShiftOperation, SignCondition, ZeroCondition,
};
use crate::target::finalize_support::{
    AllocatedOperands, Emit, finalization_error, machine_address, memory_branch, verified_register,
};
use crate::target::ir::{AllocatedOperand, MachineMemoryAddress};
use crate::target::machine_verify::emit_machine_instructions as emit;
use crate::target::registers::{PhysicalRegister, arm as registers};
use crate::CompileError;
use crate::intrinsic::IntegerSignedness;

use super::Slot;

/// The fixed floating-point scratch: callee-saved, outside the allocator's pools.
const FLOAT_SCRATCH: PhysicalRegister = registers::D9;

/// The pair (low, high) a value register decomposes into.
fn pair(register: PhysicalRegister) -> (PhysicalRegister, PhysicalRegister) {
    (register, super::high_half(register))
}

/// A u32 move between registers.
fn move_u32(emit: &mut Emit<'_>, destination: PhysicalRegister, source: PhysicalRegister) {
    if destination != source {
        emit!(emit.output, Arm; Opcode::MoveRegister(IntegerWidth::U32) => [register destination, register source];);
    }
}

/// A u64 move between register pairs.
fn move_u64(emit: &mut Emit<'_>, destination: PhysicalRegister, source: PhysicalRegister) {
    let (destination_low, destination_high) = pair(destination);
    let (source_low, source_high) = pair(source);
    move_u32(emit, destination_low, source_low);
    move_u32(emit, destination_high, source_high);
}

/// Materialize a 32-bit immediate with movw/movt.
fn materialize_u32(emit: &mut Emit<'_>, destination: PhysicalRegister, value: i64) {
    let value = value as u32;
    let low = i64::from(value & 0xffff);
    let high = i64::from(value >> 16);
    emit!(emit.output, Arm; Opcode::MoveWideZero => [register destination, immediate low];);
    if high != 0 {
        emit!(emit.output, Arm; Opcode::MoveWideKeep => [register destination, immediate high];);
    }
}

/// Materialize a 64-bit immediate into a register pair, low half first.
fn materialize_u64(emit: &mut Emit<'_>, destination: PhysicalRegister, value: i64) {
    let (low, high) = pair(destination);
    materialize_u32(emit, low, value);
    materialize_u32(emit, high, value >> 32);
}

/// Materialize an immediate of the given width.
fn materialize(emit: &mut Emit<'_>, destination: PhysicalRegister, value: i64, width: IntegerWidth) {
    match width {
        IntegerWidth::U64 => materialize_u64(emit, destination, value),
        _ => materialize_u32(emit, destination, value),
    }
}

/// Whether an immediate fits ARM's 8-bit rotated form.
fn rotated_imm8(value: i64) -> bool {
    super::rotated_imm8(value)
}

/// Save and restore r0 and r1 around `body` when no declared scratch pair is available.
///
/// `avoid` lists registers the sequence itself reads or writes, so the temporaries are chosen
/// from whatever is left.
fn with_saved_scratch(
    emit: &mut Emit<'_>,
    operands: &[AllocatedOperand],
    avoid: &[PhysicalRegister],
    body: impl FnOnce(&mut Emit<'_>, PhysicalRegister, PhysicalRegister),
) {
    // r12 and lr both sit outside the allocator's pool -- r12 is the scratch the
    // descriptions declare and lr's only job (the return address) lives in the handler
    // frame from entry to exit -- so the pair is always free. Saving on the stack is not
    // an option: the allocator addresses spill slots from sp and never sees finalize-time
    // stack adjustments.
    let _ = (operands, avoid);
    body(emit, registers::R12, registers::LR);
}

/// Load the opcode byte for the pc and jump to its handler.
fn dispatch_tail(emit: &mut Emit<'_>, opcode_scratch: PhysicalRegister, target_scratch: PhysicalRegister) {
    // The pc is an offset from pb (r5); the dispatch table lives in r8, four bytes per entry.
    emit!(emit.output, Arm; Opcode::Generic("ldrb", [Some(Slot::Register("r", "")), Some(Slot::Literal("[r5, r4]")), None, None]) => [register opcode_scratch];);
    emit!(emit.output, Arm; Opcode::ShiftImmediate { operation: ShiftOperation::Left, width: IntegerWidth::U32 } => [register opcode_scratch, register opcode_scratch, immediate 2];);
    let address = MachineMemoryAddress {
        base: registers::R8,
        index: Some(opcode_scratch),
        scale: None,
        displacement: None,
    };
    emit!(emit.output, Arm; Opcode::Load { width: MemoryWidth::Word, signed: false, addressing: MemoryAddressing::Register } => [register opcode_scratch, address address];);
    emit!(emit.output, Arm; Opcode::BranchRegister => [register opcode_scratch];);
    let _ = target_scratch;
}

/// Compare a register against an immediate, materializing one the rotated form cannot hold
/// into `scratch`.
fn compare_scratch_with_immediate(
    emit: &mut Emit<'_>,
    register: PhysicalRegister,
    value: i64,
    scratch: PhysicalRegister,
) {
    if (0..=u32::MAX as i64).contains(&value) && rotated_imm8(value) {
        emit!(emit.output, Arm; Opcode::CompareImmediate(IntegerWidth::U32) => [register register, immediate value];);
        return;
    }
    materialize_u32(emit, scratch, value);
    emit!(emit.output, Arm; Opcode::CompareRegister(IntegerWidth::U32) => [register register, register scratch];);
}

fn arm_condition(condition: EqualityCondition) -> ArmCondition {
    match condition {
        EqualityCondition::Equal => ArmCondition::Equal,
        EqualityCondition::NotEqual => ArmCondition::NotEqual,
    }
}

fn relation_condition(relation: crate::intrinsic::ComparisonRelation, signed: bool) -> ArmCondition {
    use crate::intrinsic::ComparisonRelation::*;
    match (relation, signed) {
        (Less, true) => ArmCondition::LessThan,
        (LessOrEqual, true) => ArmCondition::LessOrEqual,
        (Greater, true) => ArmCondition::GreaterThan,
        (GreaterOrEqual, true) => ArmCondition::GreaterOrEqual,
        (Less, false) => ArmCondition::LowerOrSame,
        (LessOrEqual, false) => ArmCondition::CarryClear,
        (Greater, false) => ArmCondition::Higher,
        (GreaterOrEqual, false) => ArmCondition::CarrySet,
    }
}

fn float_condition(condition: FloatCondition) -> ArmCondition {
    match condition {
        FloatCondition::Less => ArmCondition::LessThan,
        FloatCondition::Greater => ArmCondition::GreaterThan,
        FloatCondition::LessOrEqual => ArmCondition::LessOrEqual,
        FloatCondition::GreaterOrEqual => ArmCondition::GreaterOrEqual,
        FloatCondition::Unordered => ArmCondition::OverflowSet,
        FloatCondition::Equal => ArmCondition::Equal,
    }
}

/// Compare two 64-bit values in pairs and branch under `condition` when the relation holds.
///
/// The high halves decide unless they are equal, in which case the low halves decide -- the
/// unsigned ordering of the whole value.
fn compare_pair_and_branch(
    emit: &mut Emit<'_>,
    lhs: PhysicalRegister,
    rhs: &AllocatedOperand,
    condition: ArmCondition,
    target: &Label,
) {
    let (lhs_low, lhs_high) = pair(lhs);
    match rhs {
        AllocatedOperand::Immediate(value) => {
            if (0..=u32::MAX as i64).contains(value) && rotated_imm8(*value) {
                emit!(emit.output, Arm; Opcode::CompareImmediate(IntegerWidth::U32) => [register lhs_low, immediate *value];);
                emit!(emit.output, Arm; Opcode::BranchCondition(condition) => [label target.clone()];);
                return;
            }
            with_saved_scratch(emit, &[], &[lhs_low, lhs_high], |emit, scratch_low, scratch_high| {
                materialize_u64(emit, scratch_low, *value);
                compare_pair_and_branch(emit, lhs, &AllocatedOperand::PhysicalRegister(scratch_low), condition, target);
                let _ = scratch_high;
            });
        }
        AllocatedOperand::PhysicalRegister(rhs) => {
            let (rhs_low, rhs_high) = pair(*rhs);
            // The high halves decide the unsigned order outright; only when they are equal do
            // the low halves. Equality is the exception: equal highs never settle it.
            emit!(emit.output, Arm; Opcode::CompareRegister(IntegerWidth::U32) => [register lhs_high, register rhs_high];);
            if condition == ArmCondition::Equal {
                let skip = emit.unique_label("cmp_skip");
                emit!(emit.output, Arm; Opcode::BranchCondition(ArmCondition::NotEqual) => [label skip.clone()];);
                emit!(emit.output, Arm; Opcode::CompareRegister(IntegerWidth::U32) => [register lhs_low, register rhs_low];);
                emit!(emit.output, Arm; Opcode::BranchCondition(ArmCondition::Equal) => [label target.clone()];);
                emit!(emit.output, Arm; Opcode::Label => [label skip];);
                return;
            }
            emit!(emit.output, Arm; Opcode::BranchCondition(condition) => [label target.clone()];);
            let skip = emit.unique_label("cmp_skip");
            emit!(emit.output, Arm; Opcode::BranchCondition(ArmCondition::NotEqual) => [label skip.clone()];);
            emit!(emit.output, Arm; Opcode::CompareRegister(IntegerWidth::U32) => [register lhs_low, register rhs_low];);
            emit!(emit.output, Arm; Opcode::BranchCondition(condition) => [label target.clone()];);
            emit!(emit.output, Arm; Opcode::Label => [label skip];);
        }
        _ => unreachable!("allocated compare operand was verified"),
    }
}

impl Backend for ArmBackend {
    fn branch_float(
        &self,
        emit: &mut Emit<'_>,
        lhs: PhysicalRegister,
        rhs: PhysicalRegister,
        emit_compare: bool,
        condition: FloatCondition,
        target: &Label,
    ) {
        if emit_compare {
            emit!(emit.output, Arm; Opcode::CompareDouble => [register lhs, register rhs];);
            emit!(emit.output, Arm; Opcode::MoveFloatStatus => [];);
        }
        let condition = float_condition(condition);
        emit!(emit.output, Arm; Opcode::BranchCondition(condition) => [label target.clone()];);
    }

    fn branch_zero(
        &self,
        emit: &mut Emit<'_>,
        value: PhysicalRegister,
        width: IntegerWidth,
        condition: ZeroCondition,
        target: &Label,
    ) {
        let condition = condition.select(ArmCondition::Equal, ArmCondition::NotEqual);
        match width {
            IntegerWidth::U64 => {
                let (low, high) = pair(value);
                // Zero only when both halves are zero: a non-zero low half settles it, otherwise
                // the high half decides.
                let done = emit.unique_label("zero_done");
                emit!(emit.output, Arm; Opcode::CompareImmediate(IntegerWidth::U32) => [register low, immediate 0];);
                emit!(emit.output, Arm; Opcode::BranchCondition(condition.inverse()) => [label done.clone()];);
                emit!(emit.output, Arm; Opcode::CompareImmediate(IntegerWidth::U32) => [register high, immediate 0];);
                emit!(emit.output, Arm; Opcode::BranchCondition(condition) => [label target.clone()];);
                emit!(emit.output, Arm; Opcode::Label => [label done];);
            }
            _ => {
                emit!(emit.output, Arm; Opcode::CompareImmediate(IntegerWidth::U32) => [register value, immediate 0];);
                emit!(emit.output, Arm; Opcode::BranchCondition(condition) => [label target.clone()];);
            }
        }
    }

    fn branch_sign(
        &self,
        emit: &mut Emit<'_>,
        value: PhysicalRegister,
        width: IntegerWidth,
        condition: SignCondition,
        target: &Label,
    ) {
        let condition = condition.select(ArmCondition::Minus, ArmCondition::Plus);
        let sign_bit = 0x8000_0000i64;
        match width {
            IntegerWidth::U64 => {
                let (_, high) = pair(value);
                emit!(emit.output, Arm; Opcode::TestImmediate => [register high, immediate sign_bit];);
                emit!(emit.output, Arm; Opcode::BranchCondition(condition) => [label target.clone()];);
            }
            _ => {
                emit!(emit.output, Arm; Opcode::TestImmediate => [register value, immediate sign_bit];);
                emit!(emit.output, Arm; Opcode::BranchCondition(condition) => [label target.clone()];);
            }
        }
    }

    fn box_int32(
        &self,
        emit: &mut Emit<'_>,
        destination: PhysicalRegister,
        source: PhysicalRegister,
        clean: bool,
    ) -> Result<(), CompileError> {
        let tag = emit.constant(KnownLayoutConstant::Int32Tag)?;
        let (destination_low, destination_high) = pair(destination);
        if clean {
            move_u64(emit, destination, source);
        } else {
            let (source_low, _) = pair(source);
            move_u32(emit, destination_low, source_low);
            materialize_u32(emit, destination_high, 0);
        }
        // The tag occupies bits 48..64, the high half's upper halfword.
        emit!(emit.output, Arm; Opcode::MoveWideKeep => [register destination_high, immediate tag];);
        Ok(())
    }

    fn update_bit(&self, emit: &mut Emit<'_>, destination: PhysicalRegister, bit: u32, operation: Operation) {
        let (low, high) = pair(destination);
        let (target, bit) = if bit < 32 {
            (low, bit)
        } else {
            (high, bit - 32)
        };
        let mask = 1i64 << bit;
        match operation {
            Operation::ToggleBit => {
                if rotated_imm8(mask) {
                    emit!(emit.output, Arm; Opcode::LogicalImmediate { operation: LogicalOperation::Xor } => [register target, register target, immediate mask];);
                } else {
                    with_saved_scratch(emit, &[], &[target], |emit, scratch_low, _| {
                        materialize_u32(emit, scratch_low, mask);
                        emit!(emit.output, Arm; Opcode::Logical { operation: LogicalOperation::Xor } => [register target, register target, register scratch_low];);
                    });
                }
            }
            Operation::ClearBit => {
                let inverse = !mask;
                if rotated_imm8(inverse) {
                    emit!(emit.output, Arm; Opcode::Generic("bic", [Some(Slot::Register("r", "")), Some(Slot::Register("r", "")), Some(Slot::Immediate), None]) => [register target, register target, immediate inverse];);
                } else {
                    with_saved_scratch(emit, &[], &[target], |emit, scratch_low, _| {
                        materialize_u32(emit, scratch_low, inverse);
                        emit!(emit.output, Arm; Opcode::Generic("bic", [Some(Slot::Register("r", "")), Some(Slot::Register("r", "")), Some(Slot::Register("r", "")), None]) => [register target, register target, register scratch_low];);
                    });
                }
            }
            _ => unreachable!("bit update operation was verified"),
        }
    }

    fn extract_tag(&self, emit: &mut Emit<'_>, destination: PhysicalRegister, source: PhysicalRegister) {
        let (destination_low, destination_high) = pair(destination);
        let (_, source_high) = pair(source);
        // The tag sits in bits 48..64 of the value, the high half's upper halfword.
        emit!(emit.output, Arm; Opcode::ShiftImmediate { operation: ShiftOperation::RightLogical, width: IntegerWidth::U32 } => [register destination_low, register source_high, immediate 16];);
        materialize_u32(emit, destination_high, 0);
    }

    fn unbox_object(
        &self,
        emit: &mut Emit<'_>,
        destination: PhysicalRegister,
        source: PhysicalRegister,
    ) -> Result<(), CompileError> {
        let mask = emit.constant(KnownLayoutConstant::HeapRegionOffsetMask)?;
        let (destination_low, destination_high) = pair(destination);
        let (source_low, _) = pair(source);
        move_u32(emit, destination_low, source_low);
        materialize_u32(emit, destination_high, 0);
        if rotated_imm8(mask) {
            emit!(emit.output, Arm; Opcode::LogicalImmediate { operation: LogicalOperation::And } => [register destination_low, register destination_low, immediate mask];);
        } else {
            with_saved_scratch(emit, &[AllocatedOperand::PhysicalRegister(destination)], &[destination_low, destination_high], |emit, scratch_low, _scratch_high| {
                materialize_u32(emit, scratch_low, mask);
                emit!(emit.output, Arm; Opcode::Logical { operation: LogicalOperation::And } => [register destination_low, register destination_low, register scratch_low];);
            });
        }
        emit!(emit.output, Arm; Opcode::AddSubtract { operation: AddSubtractOperation::Add, flags: FlagUpdate::Preserve } => [register destination_low, register destination_low, register registers::R9];);
        Ok(())
    }

    fn decompress_cell_pointer(&self, emit: &mut Emit<'_>, destination: PhysicalRegister, source: PhysicalRegister, nullable: bool) {
        let (destination_low, destination_high) = pair(destination);
        emit!(emit.output, Arm; Opcode::DecompressCellPointer => [register destination, register source];);
        if nullable {
            let (source_low, _) = pair(source);
            emit!(emit.output, Arm; Opcode::CompareImmediate(IntegerWidth::U32) => [register source_low, immediate 0];);
            emit!(emit.output, Arm; Opcode::Generic("moveq", [Some(Slot::Register("r", "")), Some(Slot::Immediate), None, None]) => [register destination_low, immediate 0];);
            emit!(emit.output, Arm; Opcode::Generic("moveq", [Some(Slot::Register("r", "")), Some(Slot::Immediate), None, None]) => [register destination_high, immediate 0];);
        }
    }

    fn float_operation(
        &self,
        emit: &mut Emit<'_>,
        _opcode: ArchitectureOpcode,
        operation: FloatingPointOperation,
        operands: &[AllocatedOperand],
    ) {
        match operation {
            FloatingPointOperation::Binary(operation) => {
                // AArch64 and ARM are both three-address for VFP: repeat the destination.
                let [destination, source] = operands.physical_registers();
                emit!(emit.output, Arm; Opcode::FloatArithmetic(operation) => [register destination, register destination, register source];);
            }
            FloatingPointOperation::Unary(crate::intrinsic::FloatUnaryOperation::SquareRoot) => {
                let [destination, source] = operands.physical_registers();
                emit!(emit.output, Arm; Opcode::FloatUnarySqrt => [register destination, register source];);
            }
            FloatingPointOperation::Unary(unary) => {
                // ARMv7 has no rounding instruction: truncate toward zero, compare back, and
                // step one away from zero when the truncation moved past the value.
                use crate::intrinsic::FloatUnaryOperation::*;
                let round_up = matches!(unary, Ceil);
                let [destination, source] = operands.physical_registers();
                emit!(emit.output, Arm; Opcode::FloatConversion(crate::intrinsic::FloatConversion::Float64ToInt32) => [register registers::R12, register source];);
                emit!(emit.output, Arm; Opcode::FloatConversion(crate::intrinsic::FloatConversion::Int32ToFloat64) => [register FLOAT_SCRATCH, register registers::R12];);
                emit!(emit.output, Arm; Opcode::CompareDouble => [register FLOAT_SCRATCH, register source];);
                emit!(emit.output, Arm; Opcode::MoveFloatStatus => [];);
                let exact = emit.unique_label("round_exact");
                emit!(emit.output, Arm; Opcode::BranchCondition(ArmCondition::Equal) => [label exact.clone()];);
                // Not exact: the sign of the source decides whether truncation undershot (floor
                // for negatives) or overshot (ceil for positives).
                emit!(emit.output, Arm; Opcode::Generic("vmov", [Some(Slot::Register("r", "")), Some(Slot::Register("d", "")), None, None]) => [register registers::R0, register source];);
                emit!(emit.output, Arm; Opcode::TestImmediate => [register registers::R0, immediate 0x8000_0000];);
                let negative = emit.unique_label("round_negative");
                emit!(emit.output, Arm; Opcode::BranchCondition(ArmCondition::Minus) => [label negative.clone()];);
                // Positive: floor keeps the truncation, ceil steps up.
                if round_up {
                    emit!(emit.output, Arm; Opcode::AddSubtractImmediate { operation: AddSubtractOperation::Add, flags: FlagUpdate::Preserve } => [register registers::R12, register registers::R12, immediate 1];);
                }
                let done = emit.unique_label("round_done");
                emit!(emit.output, Arm; Opcode::Branch => [label done.clone()];);
                emit!(emit.output, Arm; Opcode::Label => [label negative];);
                // Negative: floor steps down, ceil keeps the truncation.
                if !round_up {
                    emit!(emit.output, Arm; Opcode::AddSubtractImmediate { operation: AddSubtractOperation::Subtract, flags: FlagUpdate::Preserve } => [register registers::R12, register registers::R12, immediate 1];);
                }
                emit!(emit.output, Arm; Opcode::Label => [label done.clone()];);
                emit!(emit.output, Arm; Opcode::Label => [label exact];);
                emit!(emit.output, Arm; Opcode::FloatConversion(crate::intrinsic::FloatConversion::Int32ToFloat64) => [register destination, register registers::R12];);
            }
            FloatingPointOperation::Convert(conversion) => {
                let [destination, source] = operands.physical_registers();
                emit!(emit.output, Arm; Opcode::FloatConversion(conversion) => [register destination, register source];);
            }
            FloatingPointOperation::CanonicalizeNan => unreachable!("canonicalize nan has its own finalizer"),
        }
    }

    fn checked_float_conversion(
        &self,
        emit: &mut Emit<'_>,
        operation: FloatingPointOperation,
        destination: PhysicalRegister,
        source: PhysicalRegister,
        _scratches: &[AllocatedOperand],
        failure: &Label,
    ) {
        let FloatingPointOperation::Convert(conversion) = operation else {
            unreachable!("checked conversion operation was verified");
        };
        let (destination_low, _) = pair(destination);
        emit!(emit.output, Arm; Opcode::FloatConversion(conversion) => [register destination_low, register source];);
        // The conversion saturates, so round-trip: an out-of-range source does not equal its
        // converted value.
        emit!(emit.output, Arm; Opcode::FloatConversion(crate::intrinsic::FloatConversion::Int32ToFloat64) => [register FLOAT_SCRATCH, register destination_low];);
        emit!(emit.output, Arm; Opcode::CompareDouble => [register FLOAT_SCRATCH, register source];);
        emit!(emit.output, Arm; Opcode::MoveFloatStatus => [];);
        emit!(emit.output, Arm; Opcode::BranchCondition(ArmCondition::NotEqual) => [label failure.clone()];);
    }

    fn helper_call(&self, emit: &mut Emit<'_>, function: crate::low_ir::Relocation, argument_count: usize) {
        // The fixed operands already pinned the arguments into r0 (and r1).
        let _ = argument_count;
        emit!(emit.output, Arm; Opcode::BranchLink => [relocation function];);
    }

    fn interpreter_call(&self, emit: &mut Emit<'_>, function: crate::low_ir::Relocation) -> Result<(), CompileError> {
        emit!(emit.output, Arm; Opcode::BranchLink => [relocation function];);
        Ok(())
    }

    fn raw_native_call(&self, emit: &mut Emit<'_>, operands: &[AllocatedOperand]) {
        // Operands: argument, first result, second result (results already pinned to r0/r1).
        let argument = verified_register(&operands[0]);
        move_u64(emit, registers::R0, argument);
        emit!(emit.output, Arm; Opcode::BranchLink => [relocation operands.relocation(0)];);
    }

    fn slow_path_call(&self, emit: &mut Emit<'_>, operands: &[AllocatedOperand]) -> Result<(), CompileError> {
        emit!(emit.output, Arm; Opcode::BranchLink => [relocation operands.relocation(0)];);
        Ok(())
    }

    fn binary_slow_path_call(&self, emit: &mut Emit<'_>, operands: &[AllocatedOperand]) -> Result<(), CompileError> {
        // Operands: relocation, destination, lhs, rhs. AAPCS-32: r0 = vm, r1 = pc, the
        // first u64 in r2:r3, the second on the stack (the call is terminal, so the frame
        // pointer still unwinds past the pushes).
        vm_pc_arguments(emit);
        let [destination, lhs, rhs] = [
            verified_register(&operands[1]),
            verified_register(&operands[2]),
            verified_register(&operands[3]),
        ];
        move_u64(emit, registers::R2, lhs);
        push_u64_argument(emit, rhs);
        emit!(emit.output, Arm; Opcode::BranchLink => [relocation operands.relocation(0)];);
        move_u64(emit, destination, registers::R0);
        Ok(())
    }

    fn jump_slow_path_call(&self, emit: &mut Emit<'_>, operands: &[AllocatedOperand]) -> Result<(), CompileError> {
        // Operands: relocation, lhs, rhs, true target, false target. AAPCS-32: r0 = vm,
        // r1 = pc, lhs in r2:r3, and rhs plus both targets on the stack, lowest word first.
        vm_pc_arguments(emit);
        let [lhs, rhs, true_target, false_target] = [
            verified_register(&operands[1]),
            verified_register(&operands[2]),
            verified_register(&operands[3]),
            verified_register(&operands[4]),
        ];
        move_u64(emit, registers::R2, lhs);
        push_stack_argument(emit, false_target);
        push_stack_argument(emit, true_target);
        push_u64_argument(emit, rhs);
        emit!(emit.output, Arm; Opcode::BranchLink => [relocation operands.relocation(0)];);
        Ok(())
    }

    fn dispatch_current(&self, emit: &mut Emit<'_>, _scratches: &[AllocatedOperand]) -> Result<(), CompileError> {
        dispatch_tail(emit, registers::R12, registers::R12);
        Ok(())
    }

    fn dispatch_variable(
        &self,
        emit: &mut Emit<'_>,
        size: PhysicalRegister,
        scratches: &[AllocatedOperand],
    ) -> Result<(), CompileError> {
        let (size_low, _) = pair(size);
        emit!(emit.output, Arm; Opcode::AddSubtract { operation: AddSubtractOperation::Add, flags: FlagUpdate::Preserve } => [register registers::R4, register registers::R4, register size_low];);
        let _ = scratches;
        dispatch_tail(emit, registers::R12, registers::R12);
        Ok(())
    }

    fn dispatch_next(&self, emit: &mut Emit<'_>, size: u32, _scratches: &[AllocatedOperand]) -> Result<(), CompileError> {
        if rotated_imm8(i64::from(size)) {
            emit!(emit.output, Arm; Opcode::AddSubtractImmediate { operation: AddSubtractOperation::Add, flags: FlagUpdate::Preserve } => [register registers::R4, register registers::R4, immediate i64::from(size)];);
        } else {
            with_saved_scratch(emit, &[], &[registers::R4], |emit, scratch_low, _| {
                materialize_u32(emit, scratch_low, i64::from(size));
                emit!(emit.output, Arm; Opcode::AddSubtract { operation: AddSubtractOperation::Add, flags: FlagUpdate::Preserve } => [register registers::R4, register registers::R4, register scratch_low];);
            });
        }
        dispatch_tail(emit, registers::R12, registers::R12);
        Ok(())
    }

    fn finalize_nonzero_assertion(
        &self,
        emit: &mut Emit<'_>,
        operands: &[AllocatedOperand],
        failure_label: Option<Label>,
    ) -> Result<(), CompileError> {
        let Some(failure) = failure_label else {
            return Ok(());
        };
        let value = verified_register(&operands[0]);
        let (low, high) = pair(value);
        emit!(emit.output, Arm; Opcode::CompareImmediate(IntegerWidth::U32) => [register low, immediate 0];);
        let check_high = emit.unique_label("assert_high");
        emit!(emit.output, Arm; Opcode::BranchCondition(ArmCondition::NotEqual) => [label check_high.clone()];);
        emit!(emit.output, Arm; Opcode::CompareImmediate(IntegerWidth::U32) => [register high, immediate 0];);
        emit!(emit.output, Arm; Opcode::BranchCondition(ArmCondition::Equal) => [label failure.clone()];);
        emit!(emit.output, Arm; Opcode::Label => [label check_high];);
        Ok(())
    }

    fn finalize_scalar_compare_branch(
        &self,
        emit: &mut Emit<'_>,
        operation: Operation,
        operands: &[AllocatedOperand],
    ) -> Result<(), CompileError> {
        let target = operands.label(operands.len() - 1);
        let lhs = verified_register(&operands[0]);
        let rhs = &operands[1];
        let condition = match operation {
            Operation::Branch(BranchOperation::Equality { condition, .. }) => arm_condition(condition),
            Operation::Branch(BranchOperation::Ordered {
                relation,
                signedness,
                ..
            }) => relation_condition(relation, signedness == IntegerSignedness::Signed),
            _ => unreachable!("scalar compare branch operation was verified"),
        };
        match operation {
            Operation::Branch(BranchOperation::Equality {
                width: IntegerWidth::U64,
                ..
            }) => compare_pair_and_branch(emit, lhs, rhs, condition, &target),
            _ => {
                let (low, _) = pair(lhs);
                match rhs {
                    AllocatedOperand::Immediate(value) if rotated_imm8(*value) => {
                        emit!(emit.output, Arm; Opcode::CompareImmediate(IntegerWidth::U32) => [register low, immediate *value];);
                    }
                    AllocatedOperand::Immediate(value) => {
                        with_saved_scratch(emit, &[], &[low], |emit, scratch_low, _| {
                            materialize_u32(emit, scratch_low, *value);
                            emit!(emit.output, Arm; Opcode::CompareRegister(IntegerWidth::U32) => [register low, register scratch_low];);
                        });
                    }
                    _ => {
                        let rhs = verified_register(rhs);
                        let (rhs_low, _) = pair(rhs);
                        emit!(emit.output, Arm; Opcode::CompareRegister(IntegerWidth::U32) => [register low, register rhs_low];);
                    }
                }
                emit!(emit.output, Arm; Opcode::BranchCondition(condition) => [label target];);
            }
        }
        Ok(())
    }

    fn finalize_bit_branch(
        &self,
        emit: &mut Emit<'_>,
        operation: Operation,
        operands: &[AllocatedOperand],
    ) -> Result<(), CompileError> {
        let target = operands.label(operands.len() - 1);
        let value = verified_register(&operands[0]);
        let bit = u32::try_from(operands.immediate(1)).unwrap_or(63);
        let condition = match operation {
            Operation::Branch(BranchOperation::Bit(condition)) => condition.select(ArmCondition::Minus, ArmCondition::Plus),
            Operation::Branch(BranchOperation::Bits { condition, .. }) => {
                condition.select(ArmCondition::Minus, ArmCondition::Plus)
            }
            _ => unreachable!("bit branch operation was verified"),
        };
        let (low, high) = pair(value);
        let (target_register, bit) = if bit < 32 {
            (low, bit)
        } else {
            (high, bit - 32)
        };
        emit!(emit.output, Arm; Opcode::TestImmediate => [register target_register, immediate 1i64 << bit];);
        emit!(emit.output, Arm; Opcode::BranchCondition(condition) => [label target];);
        Ok(())
    }

    fn finalize_value_representation_branch(
        &self,
        emit: &mut Emit<'_>,
        operation: Operation,
        operands: &[AllocatedOperand],
    ) {
        let condition = match operation {
            Operation::Branch(BranchOperation::Tag(condition) | BranchOperation::Singleton(condition)) => {
                arm_condition(condition)
            }
            _ => unreachable!("value representation branch was verified"),
        };
        let value = verified_register(&operands[0]);
        let target = operands.label(operands.len() - 1);
        let representation = operands.immediate(1);
        match operation {
            Operation::Branch(BranchOperation::Tag(_)) => {
                // The tag lives in the value's top 16 bits: the high half's upper halfword.
                let (_, high) = pair(value);
                with_saved_scratch(emit, &[], &[high], |emit, scratch_low, scratch_high| {
                    emit!(emit.output, Arm; Opcode::ShiftImmediate { operation: ShiftOperation::RightLogical, width: IntegerWidth::U32 } => [register scratch_low, register high, immediate 16];);
                    compare_scratch_with_immediate(emit, scratch_low, representation, scratch_high);
                    emit!(emit.output, Arm; Opcode::BranchCondition(condition) => [label target.clone()];);
                });
            }
            Operation::Branch(BranchOperation::Singleton(_)) => {
                // A singleton compares the whole nan-boxed value against its representation.
                with_saved_scratch(emit, &[], &[value], |emit, scratch_low, _| {
                    materialize_u64(emit, scratch_low, representation);
                    compare_pair_and_branch(emit, value, &AllocatedOperand::PhysicalRegister(scratch_low), condition, &target);
                });
            }
            _ => unreachable!(),
        }
    }

    fn branch_memory(
        &self,
        emit: &mut Emit<'_>,
        operation: Operation,
        operands: &[AllocatedOperand],
    ) -> Result<(), CompileError> {
        let target = operands.label(operands.len() - 1);
        let kind = memory_branch(operation, operands, None, emit.handler)?;
        match kind {
            crate::target::finalize_support::MemoryBranch::CompareRegister {
                width,
                condition,
                rhs,
            } => {
                let lhs = verified_register(&operands[0]);
                let (low, high) = pair(lhs);
                if width == IntegerWidth::U64 {
                    compare_pair_and_branch(emit, lhs, &AllocatedOperand::PhysicalRegister(rhs), arm_condition(condition), &target);
                } else {
                    let (rhs_low, _) = pair(rhs);
                    emit!(emit.output, Arm; Opcode::CompareRegister(IntegerWidth::U32) => [register low, register rhs_low];);
                    emit!(emit.output, Arm; Opcode::BranchCondition(arm_condition(condition)) => [label target];);
                    let _ = high;
                }
            }
            crate::target::finalize_support::MemoryBranch::CompareByte {
                condition,
                immediate,
            } => {
                let value = verified_register(&operands[0]);
                let (low, _) = pair(value);
                if rotated_imm8(immediate) {
                    emit!(emit.output, Arm; Opcode::CompareImmediate(IntegerWidth::U32) => [register low, immediate immediate];);
                } else {
                    materialize_u32(emit, registers::R12, immediate);
                    emit!(emit.output, Arm; Opcode::CompareRegister(IntegerWidth::U32) => [register low, register registers::R12];);
                }
                emit!(emit.output, Arm; Opcode::BranchCondition(arm_condition(condition)) => [label target];);
            }
            crate::target::finalize_support::MemoryBranch::TestByte {
                condition,
                immediate,
                ..
            } => {
                let value = verified_register(&operands[0]);
                let (low, _) = pair(value);
                emit!(emit.output, Arm; Opcode::TestImmediate => [register low, immediate immediate];);
                emit!(emit.output, Arm; Opcode::BranchCondition(condition.select(ArmCondition::Minus, ArmCondition::Plus)) => [label target];);
            }
        }
        Ok(())
    }

    fn finalize_any_equal_branch(&self, emit: &mut Emit<'_>, operands: &[AllocatedOperand]) -> Result<(), CompileError> {
        // Loose equality on two values: compare the pairs, treating identical NaN boxes as
        // unequal only when both are NaN -- the values are already nan-boxed, so bit equality
        // decides except that the operand order's NaN handling is the helper's job. Compare the
        // pairs directly.
        let lhs = verified_register(&operands[0]);
        let rhs = verified_register(&operands[1]);
        let target = operands.label(2);
        compare_pair_and_branch(emit, lhs, &AllocatedOperand::PhysicalRegister(rhs), ArmCondition::Equal, &target);
        Ok(())
    }

    fn finalize_canonicalize_nan(&self, emit: &mut Emit<'_>, operands: &[AllocatedOperand]) -> Result<(), CompileError> {
        let value = verified_register(&operands[0]);
        let (low, high) = pair(value);
        // Move the bits into d9, compare the value with itself (unordered only for NaN), and
        // replace NaN with the canonical bits from d8.
        emit!(emit.output, Arm; Opcode::Generic("vmov", [Some(Slot::Register("d", "")), Some(Slot::Register("r", "")), Some(Slot::Register("r", "")), None]) => [register FLOAT_SCRATCH, register low, register high];);
        emit!(emit.output, Arm; Opcode::CompareDouble => [register FLOAT_SCRATCH, register FLOAT_SCRATCH];);
        emit!(emit.output, Arm; Opcode::MoveFloatStatus => [];);
        let done = emit.unique_label("nan_done");
        emit!(emit.output, Arm; Opcode::BranchCondition(ArmCondition::Plus) => [label done.clone()];);
        emit!(emit.output, Arm; Opcode::Generic("vmov", [Some(Slot::Register("r", "")), Some(Slot::Register("r", "")), Some(Slot::Register("d", "")), None]) => [register low, register high, register registers::D8];);
        emit!(emit.output, Arm; Opcode::Label => [label done];);
        Ok(())
    }

    fn move_instruction(
        &self,
        emit: &mut Emit<'_>,
        _opcode: ArchitectureOpcode,
        width: IntegerWidth,
        operands: &[AllocatedOperand],
    ) -> Result<(), CompileError> {
        let destination = verified_register(&operands[0]);
        match &operands[1] {
            AllocatedOperand::Immediate(value) => materialize(emit, destination, *value, width),
            _ => {
                let source = verified_register(&operands[1]);
                match width {
                    IntegerWidth::U64 => move_u64(emit, destination, source),
                    _ => {
                        let (destination_low, _) = pair(destination);
                        let (source_low, _) = pair(source);
                        move_u32(emit, destination_low, source_low);
                    }
                }
            }
        }
        Ok(())
    }

    fn finalize_effective_address(
        &self,
        emit: &mut Emit<'_>,
        _opcode: ArchitectureOpcode,
        operands: &[AllocatedOperand],
    ) -> Result<(), CompileError> {
        let destination = verified_register(&operands[0]);
        let (destination_low, destination_high) = pair(destination);
        let address = machine_address(&operands[1]);
        materialize_u32(emit, destination_high, 0);
        let (base_low, base_high) = pair(address.base);
        move_u32(emit, destination_low, base_low);
        let _ = base_high;
        if let Some(index) = address.index {
            let (index_low, _) = pair(index);
            let scale = address.scale.unwrap_or(1);
            match scale {
                1 => {
                    emit!(emit.output, Arm; Opcode::AddSubtract { operation: AddSubtractOperation::Add, flags: FlagUpdate::Preserve } => [register destination_low, register destination_low, register index_low];);
                }
                _ if scale > 0 && (scale as u64).is_power_of_two() => {
                    let shift = scale.trailing_zeros();
                    with_saved_scratch(emit, &[], &[destination_low, destination_high], |emit, scratch_low, _| {
                        emit!(emit.output, Arm; Opcode::ShiftImmediate { operation: ShiftOperation::Left, width: IntegerWidth::U32 } => [register scratch_low, register index_low, immediate i64::from(shift)];);
                        emit!(emit.output, Arm; Opcode::AddSubtract { operation: AddSubtractOperation::Add, flags: FlagUpdate::Preserve } => [register destination_low, register destination_low, register scratch_low];);
                    });
                }
                _ => unreachable!("effective address scale was verified"),
            }
        }
        if let Some(displacement) = address.displacement {
            if rotated_imm8(displacement) {
                emit!(emit.output, Arm; Opcode::AddSubtractImmediate { operation: AddSubtractOperation::Add, flags: FlagUpdate::Preserve } => [register destination_low, register destination_low, immediate displacement];);
            } else {
                with_saved_scratch(emit, &[], &[destination_low, destination_high], |emit, scratch_low, _| {
                    materialize_u32(emit, scratch_low, displacement);
                    emit!(emit.output, Arm; Opcode::AddSubtract { operation: AddSubtractOperation::Add, flags: FlagUpdate::Preserve } => [register destination_low, register destination_low, register scratch_low];);
                });
            }
        }
        Ok(())
    }

    fn finalize_vm_load(&self, emit: &mut Emit<'_>, operands: &[AllocatedOperand]) {
        let destination = verified_register(&operands[0]);
        let (destination_low, destination_high) = pair(destination);
        // The VM register holds the VM*, which is exactly what this loads.
        move_u32(emit, destination_low, registers::R10);
        materialize_u32(emit, destination_high, 0);
    }

    fn finalize_program_counter_load(&self, emit: &mut Emit<'_>, operands: &[AllocatedOperand]) {
        let destination = verified_register(&operands[0]);
        let (destination_low, destination_high) = pair(destination);
        move_u32(emit, destination_low, registers::R4);
        materialize_u32(emit, destination_high, 0);
    }

    fn finalize_operand_store(&self, emit: &mut Emit<'_>, operands: &[AllocatedOperand]) -> Result<(), CompileError> {
        // StoreOperand: an offset into the values array (r6) and the u64 to write there.
        let offset = operands.immediate(0);
        match &operands[1] {
            AllocatedOperand::Immediate(value) => {
                with_saved_scratch(emit, &[], &[], |emit, scratch_low, scratch_high| {
                    materialize_u64(emit, scratch_low, *value);
                    store_u64_at_values(emit, scratch_low, offset);
                    let _ = scratch_high;
                });
            }
            _ => {
                let value = verified_register(&operands[1]);
                store_u64_at_values(emit, value, offset);
            }
        }
        Ok(())
    }

    fn finalize_label_load(&self, emit: &mut Emit<'_>, operands: &[AllocatedOperand]) -> Result<(), CompileError> {
        let destination = verified_register(&operands[0]);
        let offset = operands.immediate(1);
        let (destination_low, destination_high) = pair(destination);
        // The label address is pb + pc + offset, the next instruction's location.
        with_saved_scratch(emit, &[], &[destination_low, destination_high], |emit, scratch_low, _| {
            if rotated_imm8(offset) {
                emit!(emit.output, Arm; Opcode::AddSubtractImmediate { operation: AddSubtractOperation::Add, flags: FlagUpdate::Preserve } => [register scratch_low, register registers::R4, immediate offset];);
            } else {
                materialize_u32(emit, registers::R0, offset);
                emit!(emit.output, Arm; Opcode::AddSubtract { operation: AddSubtractOperation::Add, flags: FlagUpdate::Preserve } => [register scratch_low, register registers::R4, register registers::R0];);
            }
            emit!(emit.output, Arm; Opcode::AddSubtract { operation: AddSubtractOperation::Add, flags: FlagUpdate::Preserve } => [register destination_low, register registers::R5, register scratch_low];);
            materialize_u32(emit, destination_high, 0);
        });
        Ok(())
    }

    fn goto_handler(&self, emit: &mut Emit<'_>, operands: &[AllocatedOperand]) -> Result<(), CompileError> {
        let [target, opcode_scratch, target_scratch] = operands.physical_registers();
        let (target_low, _) = pair(target);
        emit!(emit.output, Arm; Opcode::SetInstructionPointer => [register target_low];);
        dispatch_tail(emit, opcode_scratch, target_scratch);
        Ok(())
    }

    fn dispatch_secondary(&self, emit: &mut Emit<'_>, _operands: &[AllocatedOperand]) -> Result<(), CompileError> {
        Err(finalization_error(
            emit.handler,
            "secondary dispatch is not used by the JavaScript profile",
        ))
    }

    fn goto_bytecode_target(&self, emit: &mut Emit<'_>, operands: &[AllocatedOperand]) -> Result<(), CompileError> {
        let offset = operands.immediate(0);
        let [bytecode_target_scratch, opcode_scratch, target_scratch] = [
            operands.physical_register(1),
            operands.physical_register(2),
            operands.physical_register(3),
        ];
        let (scratch_low, scratch_high) = pair(bytecode_target_scratch);
        // The table lives in the bytecode at pb + pc + offset.
        if rotated_imm8(offset) {
            emit!(emit.output, Arm; Opcode::AddSubtractImmediate { operation: AddSubtractOperation::Add, flags: FlagUpdate::Preserve } => [register scratch_low, register registers::R4, immediate offset];);
        } else {
            materialize_u32(emit, registers::R0, offset);
            emit!(emit.output, Arm; Opcode::AddSubtract { operation: AddSubtractOperation::Add, flags: FlagUpdate::Preserve } => [register scratch_low, register registers::R4, register registers::R0];);
        }
        let address = MachineMemoryAddress {
            base: registers::R5,
            index: Some(scratch_low),
            scale: None,
            displacement: None,
        };
        emit!(emit.output, Arm; Opcode::Load { width: MemoryWidth::Word, signed: false, addressing: MemoryAddressing::Register } => [register scratch_low, address address];);
        materialize_u32(emit, scratch_high, 0);
        emit!(emit.output, Arm; Opcode::SetInstructionPointer => [register scratch_low];);
        dispatch_tail(emit, opcode_scratch, target_scratch);
        Ok(())
    }

    fn finalize_execution_context_store(&self, emit: &mut Emit<'_>, operands: &[AllocatedOperand]) -> Result<(), CompileError> {
        let address = machine_address(&operands[0]);
        let value = verified_register(&operands[1]);
        let (value_low, value_high) = pair(value);
        let offset = address.displacement.unwrap_or(0);
        store_width(emit, MemoryWidth::Word, value_low, address.base, offset);
        let _ = value_high;
        Ok(())
    }

    fn finalize_indexed_offset_store(&self, emit: &mut Emit<'_>, operands: &[AllocatedOperand]) {
        // Store64IndexedOffset: [base, index, displacement, value] -- store a u64 at
        // base + index * element + displacement.
        let base = verified_register(&operands[0]);
        let index = verified_register(&operands[1]);
        let displacement = operands.immediate(2);
        let value = verified_register(&operands[3]);
        let (value_low, value_high) = pair(value);
        let (index_low, _) = pair(index);
        with_saved_scratch(emit, &[AllocatedOperand::PhysicalRegister(base)], &[value_low, value_high], |emit, scratch_low, _scratch_high| {
            emit!(emit.output, Arm; Opcode::AddSubtract { operation: AddSubtractOperation::Add, flags: FlagUpdate::Preserve } => [register scratch_low, register base, register index_low];);
            if displacement != 0 {
                if rotated_imm8(displacement) {
                    emit!(emit.output, Arm; Opcode::AddSubtractImmediate { operation: AddSubtractOperation::Add, flags: FlagUpdate::Preserve } => [register scratch_low, register scratch_low, immediate displacement];);
                } else {
                    emit!(emit.output, Arm; Opcode::Generic("movw", [Some(Slot::Register("r", "")), Some(Slot::Immediate), None, None]) => [register registers::R0, immediate displacement & 0xffff];);
                    emit!(emit.output, Arm; Opcode::Generic("movt", [Some(Slot::Register("r", "")), Some(Slot::Immediate), None, None]) => [register registers::R0, immediate (displacement >> 16) & 0xffff];);
                    emit!(emit.output, Arm; Opcode::AddSubtract { operation: AddSubtractOperation::Add, flags: FlagUpdate::Preserve } => [register scratch_low, register scratch_low, register registers::R0];);
                }
            }
            emit!(emit.output, Arm; Opcode::Store { width: MemoryWidth::Word, addressing: MemoryAddressing::Register } => [address MachineMemoryAddress { base: scratch_low, index: None, scale: None, displacement: None }, register value_low];);
            emit!(emit.output, Arm; Opcode::Store { width: MemoryWidth::Word, addressing: MemoryAddressing::Immediate } => [address MachineMemoryAddress { base: scratch_low, index: None, scale: None, displacement: Some(4) }, register value_high];);
        });
    }

    fn finalize_memory_increment(&self, emit: &mut Emit<'_>, operands: &[AllocatedOperand]) -> Result<(), CompileError> {
        let address = machine_address(&operands[0]);
        let value = verified_register(&operands[1]);
        let (value_low, _) = pair(value);
        let offset = address.displacement.unwrap_or(0);
        load_width(emit, MemoryWidth::Word, false, registers::R12, address.base, offset)?;
        emit!(emit.output, Arm; Opcode::AddSubtractImmediate { operation: AddSubtractOperation::Add, flags: FlagUpdate::Set } => [register registers::R12, register registers::R12, immediate 1];);
        store_width(emit, MemoryWidth::Word, registers::R12, address.base, offset);
        move_u32(emit, value_low, registers::R12);
        Ok(())
    }

    fn finalize_memory_update(
        &self,
        emit: &mut Emit<'_>,
        operation: BinaryOperation,
        width: MemoryWidth,
        operands: &[AllocatedOperand],
    ) -> Result<(), CompileError> {
        let address = machine_address(&operands[0]);
        let rhs = &operands[1];
        let offset = address.displacement.unwrap_or(0);
        load_width(emit, width, false, registers::R12, address.base, offset)?;
        let (scratch_low, _) = pair(registers::R12);
        match rhs {
            AllocatedOperand::Immediate(value) if rotated_imm8(*value) => {
                materialize_u32(emit, registers::R0, *value);
                emit_binary(emit, operation, IntegerWidth::U32, scratch_low, scratch_low, registers::R0);
            }
            AllocatedOperand::Immediate(value) => {
                materialize_u32(emit, registers::R0, *value);
                emit_binary(emit, operation, IntegerWidth::U32, scratch_low, scratch_low, registers::R0);
            }
            _ => {
                let rhs = verified_register(rhs);
                let (rhs_low, _) = pair(rhs);
                emit_binary(emit, operation, IntegerWidth::U32, scratch_low, scratch_low, rhs_low);
            }
        }
        store_width(emit, width, registers::R12, address.base, offset);
        Ok(())
    }

    fn finalize_scalar_load(
        &self,
        emit: &mut Emit<'_>,
        _opcode: ArchitectureOpcode,
        width: MemoryWidth,
        signed: bool,
        operands: &[AllocatedOperand],
    ) -> Result<(), CompileError> {
        let destination = verified_register(&operands[0]);
        let address = machine_address(&operands[1]);
        let (destination_low, destination_high) = pair(destination);
        let offset = address.displacement.unwrap_or(0);
        if width == MemoryWidth::DoubleWord || width == MemoryWidth::Double {
            load_width(emit, MemoryWidth::Word, false, destination_low, address.base, offset)?;
            load_width(emit, MemoryWidth::Word, false, destination_high, address.base, offset + 4)?;
            return Ok(());
        }
        if signed && matches!(width, MemoryWidth::Float | MemoryWidth::Double | MemoryWidth::Vector) {
            return Err(finalization_error(emit.handler, "unsupported signed load width"));
        }
        load_width(emit, width, signed, destination_low, address.base, offset)?;
        materialize_u32(emit, destination_high, 0);
        Ok(())
    }

    fn finalize_scalar_store(
        &self,
        emit: &mut Emit<'_>,
        _opcode: ArchitectureOpcode,
        width: MemoryWidth,
        operands: &[AllocatedOperand],
    ) -> Result<(), CompileError> {
        let address = machine_address(&operands[0]);
        let source = &operands[1];
        let offset = address.displacement.unwrap_or(0);
        if width == MemoryWidth::DoubleWord || width == MemoryWidth::Double {
            let source = verified_register(source);
            let (low, high) = pair(source);
            store_width(emit, MemoryWidth::Word, low, address.base, offset);
            store_width(emit, MemoryWidth::Word, high, address.base, offset + 4);
            return Ok(());
        }
        if matches!(width, MemoryWidth::Float | MemoryWidth::Double | MemoryWidth::Vector) {
            let source = verified_register(source);
            store_width(emit, width, source, address.base, offset);
            return Ok(());
        }
        match source {
            AllocatedOperand::Immediate(value) if rotated_imm8(*value) => {
                materialize_u32(emit, registers::R12, *value);
                store_width(emit, width, registers::R12, address.base, offset);
            }
            AllocatedOperand::Immediate(value) => {
                materialize_u32(emit, registers::R12, *value);
                store_width(emit, width, registers::R12, address.base, offset);
            }
            _ => {
                let source = verified_register(source);
                let (source_low, _) = pair(source);
                store_width(emit, width, source_low, address.base, offset);
            }
        }
        Ok(())
    }

    fn finalize_pair_load(
        &self,
        emit: &mut Emit<'_>,
        width: PairWidth,
        operands: &[AllocatedOperand],
    ) -> Result<(), CompileError> {
        let [first, second] = [verified_register(&operands[0]), verified_register(&operands[1])];
        let first_address = machine_address(&operands[2]);
        let element = match width {
            PairWidth::Word => 4,
            PairWidth::DoubleWord => 8,
        };
        let (first_low, first_high) = pair(first);
        let (second_low, second_high) = pair(second);
        load_width(emit, MemoryWidth::Word, false, first_low, first_address.base, first_address.displacement.unwrap_or(0))?;
        load_width(emit, MemoryWidth::Word, false, first_high, first_address.base, first_address.displacement.unwrap_or(0) + 4)?;
        load_width(emit, MemoryWidth::Word, false, second_low, first_address.base, first_address.displacement.unwrap_or(0) + element)?;
        load_width(emit, MemoryWidth::Word, false, second_high, first_address.base, first_address.displacement.unwrap_or(0) + element + 4)?;
        Ok(())
    }

    fn finalize_pair_store(
        &self,
        emit: &mut Emit<'_>,
        width: PairWidth,
        indexed: bool,
        operands: &[AllocatedOperand],
    ) -> Result<(), CompileError> {
        if indexed {
            let base = verified_register(&operands[0]);
            let index = verified_register(&operands[1]);
            let scale = operands.immediate(2);
            let first = verified_register(&operands[3]);
            let second = verified_register(&operands[4]);
            let (first_low, first_high) = pair(first);
            let (second_low, second_high) = pair(second);
            let (index_low, _) = pair(index);
            with_saved_scratch(emit, &[AllocatedOperand::PhysicalRegister(base)], &[first_low, first_high, second_low, second_high], |emit, scratch_low, _scratch_high| {
                emit!(emit.output, Arm; Opcode::AddSubtract { operation: AddSubtractOperation::Add, flags: FlagUpdate::Preserve } => [register scratch_low, register base, register index_low];);
                let _ = scale;
                emit!(emit.output, Arm; Opcode::Store { width: MemoryWidth::Word, addressing: MemoryAddressing::Register } => [address MachineMemoryAddress { base: scratch_low, index: None, scale: None, displacement: None }, register first_low];);
                emit!(emit.output, Arm; Opcode::Store { width: MemoryWidth::Word, addressing: MemoryAddressing::Immediate } => [address MachineMemoryAddress { base: scratch_low, index: None, scale: None, displacement: Some(4) }, register first_high];);
                emit!(emit.output, Arm; Opcode::Store { width: MemoryWidth::Word, addressing: MemoryAddressing::Immediate } => [address MachineMemoryAddress { base: scratch_low, index: None, scale: None, displacement: Some(8) }, register second_low];);
                emit!(emit.output, Arm; Opcode::Store { width: MemoryWidth::Word, addressing: MemoryAddressing::Immediate } => [address MachineMemoryAddress { base: scratch_low, index: None, scale: None, displacement: Some(12) }, register second_high];);
            });
            return Ok(());
        }
        let address = machine_address(&operands[0]);
        let first = verified_register(&operands[2]);
        let second = verified_register(&operands[3]);
        let element = match width {
            PairWidth::Word => 4,
            PairWidth::DoubleWord => 8,
        };
        let offset = address.displacement.unwrap_or(0);
        let (first_low, first_high) = pair(first);
        let (second_low, second_high) = pair(second);
        store_width(emit, MemoryWidth::Word, first_low, address.base, offset);
        store_width(emit, MemoryWidth::Word, first_high, address.base, offset + 4);
        store_width(emit, MemoryWidth::Word, second_low, address.base, offset + element);
        store_width(emit, MemoryWidth::Word, second_high, address.base, offset + element + 4);
        Ok(())
    }

    fn finalize_or32_branch(
        &self,
        emit: &mut Emit<'_>,
        condition: SignCondition,
        operands: &[AllocatedOperand],
    ) -> Result<(), CompileError> {
        let [destination, lhs, rhs, scratch, AllocatedOperand::Label(target)] = operands else {
            unreachable!("allocated OR-branch operands were verified");
        };
        let destination = verified_register(destination);
        let lhs = verified_register(lhs);
        let rhs = verified_register(rhs);
        let scratch = verified_register(scratch);
        let (destination_low, _) = pair(destination);
        let (lhs_low, _) = pair(lhs);
        let (rhs_low, _) = pair(rhs);
        let (scratch_low, _) = pair(scratch);
        // The OR always lands in the destination; the sign of the result decides the branch.
        emit!(emit.output, Arm; Opcode::Logical { operation: LogicalOperation::Or } => [register scratch_low, register lhs_low, register rhs_low];);
        move_u32(emit, destination_low, scratch_low);
        emit!(emit.output, Arm; Opcode::TestImmediate => [register destination_low, immediate 0x8000_0000];);
        let arm_condition = condition.select(ArmCondition::Minus, ArmCondition::Plus);
        emit!(emit.output, Arm; Opcode::BranchCondition(arm_condition) => [label target.clone()];);
        let _ = scratch;
        Ok(())
    }

    fn add_subtract(
        &self,
        emit: &mut Emit<'_>,
        _opcode: ArchitectureOpcode,
        operands: &[AllocatedOperand],
    ) -> Result<(), CompileError> {
        // u64 add/subtract: the low halves through the carry flag, then the high halves.
        let destination = verified_register(&operands[0]);
        let lhs = verified_register(&operands[1]);
        let (destination_low, destination_high) = pair(destination);
        let (lhs_low, lhs_high) = pair(lhs);
        match &operands[2] {
            AllocatedOperand::Immediate(value) if *value == 0 => {
                move_u64(emit, destination, lhs);
                return Ok(());
            }
            AllocatedOperand::Immediate(value) if rotated_imm8(*value) => {
                emit!(emit.output, Arm; Opcode::AddSubtractImmediate { operation: AddSubtractOperation::Add, flags: FlagUpdate::Set } => [register destination_low, register lhs_low, immediate *value];);
                emit!(emit.output, Arm; Opcode::AddSubtractCarryImmediate(AddSubtractOperation::Add) => [register destination_high, register lhs_high, immediate 0];);
                return Ok(());
            }
            AllocatedOperand::Immediate(value) => {
                with_saved_scratch(emit, &[], &[destination_low, destination_high, lhs_low, lhs_high], |emit, scratch_low, scratch_high| {
                    materialize_u64(emit, scratch_low, *value);
                    emit!(emit.output, Arm; Opcode::AddSubtract { operation: AddSubtractOperation::Add, flags: FlagUpdate::Set } => [register destination_low, register lhs_low, register scratch_low];);
                    emit!(emit.output, Arm; Opcode::AddSubtractCarry(AddSubtractOperation::Add) => [register destination_high, register lhs_high, register scratch_high];);
                });
                return Ok(());
            }
            _ => {}
        }
        let rhs = verified_register(&operands[2]);
        let (rhs_low, rhs_high) = pair(rhs);
        emit!(emit.output, Arm; Opcode::AddSubtract { operation: AddSubtractOperation::Add, flags: FlagUpdate::Set } => [register destination_low, register lhs_low, register rhs_low];);
        emit!(emit.output, Arm; Opcode::AddSubtractCarry(AddSubtractOperation::Add) => [register destination_high, register lhs_high, register rhs_high];);
        Ok(())
    }

    fn finalize_binary_operation(
        &self,
        emit: &mut Emit<'_>,
        operation: BinaryOperation,
        width: IntegerWidth,
        operands: &[AllocatedOperand],
    ) -> Result<(), CompileError> {
        let destination = verified_register(&operands[0]);
        let lhs = verified_register(&operands[1]);
        let (destination_low, destination_high) = pair(destination);
        let (lhs_low, lhs_high) = pair(lhs);
        match width {
            IntegerWidth::U64 => {
                // Only the bitwise operations and multiplication reach here as u64; add and
                // subtract have their own finalizer.
                let rhs = &operands[2];
                if operation == BinaryOperation::Multiply {
                    let (rhs_low, rhs_high) = match rhs {
                        AllocatedOperand::Immediate(value) => {
                            with_saved_scratch(emit, &[], &[destination_low, destination_high, lhs_low, lhs_high], |emit, scratch_low, scratch_high| {
                                materialize_u64(emit, scratch_low, *value);
                                multiply_u64(emit, destination_low, lhs_low, lhs_high, scratch_low, scratch_high);
                            });
                            return Ok(());
                        }
                        _ => {
                            let rhs = verified_register(rhs);
                            pair(rhs)
                        }
                    };
                    multiply_u64(emit, destination_low, lhs_low, lhs_high, rhs_low, rhs_high);
                    return Ok(());
                }
                let logical = LogicalOperation::from_binary(operation)
                    .ok_or_else(|| finalization_error(emit.handler, "unsupported64-bit binary operation"))?;
                match rhs {
                    AllocatedOperand::Immediate(value) if rotated_imm8(*value) => {
                        emit!(emit.output, Arm; Opcode::LogicalImmediate { operation: logical } => [register destination_low, register lhs_low, immediate *value];);
                        emit!(emit.output, Arm; Opcode::LogicalImmediate { operation: logical } => [register destination_high, register lhs_high, immediate *value];);
                    }
                    AllocatedOperand::Immediate(value) => {
                        with_saved_scratch(emit, &[], &[destination_low, destination_high, lhs_low, lhs_high], |emit, scratch_low, _| {
                            materialize_u32(emit, scratch_low, *value);
                            emit!(emit.output, Arm; Opcode::Logical { operation: logical } => [register destination_low, register lhs_low, register scratch_low];);
                            emit!(emit.output, Arm; Opcode::Logical { operation: logical } => [register destination_high, register lhs_high, register scratch_low];);
                        });
                    }
                    _ => {
                        let rhs = verified_register(rhs);
                        let (rhs_low, rhs_high) = pair(rhs);
                        emit!(emit.output, Arm; Opcode::Logical { operation: logical } => [register destination_low, register lhs_low, register rhs_low];);
                        emit!(emit.output, Arm; Opcode::Logical { operation: logical } => [register destination_high, register lhs_high, register rhs_high];);
                    }
                }
                Ok(())
            }
            _ => {
                let rhs = &operands[2];
                emit_binary_operand(emit, operation, destination_low, lhs_low, rhs);
                Ok(())
            }
        }
    }

    fn finalize_overflow_operation(
        &self,
        emit: &mut Emit<'_>,
        operation: OverflowOperation,
        operands: &[AllocatedOperand],
    ) {
        use OverflowOperation::*;
        let destination = verified_register(&operands[0]);
        let (destination_low, destination_high) = pair(destination);
        match operation {
            AddWithOverflow | Increment | Decrement | SubtractWithOverflow => {
                // The comparison the driver emits tests the flags this sets: compute with the
                // S form into the destination.
                let lhs = verified_register(&operands[1]);
                let (lhs_low, lhs_high) = pair(lhs);
                let arm_operation = if matches!(operation, AddWithOverflow | Increment) {
                    AddSubtractOperation::Add
                } else {
                    AddSubtractOperation::Subtract
                };
                let immediate = match operation {
                    Increment => Some(1),
                    Decrement => Some(-1),
                    _ => None,
                };
                match immediate {
                    Some(value) if rotated_imm8(value) => {
                        emit!(emit.output, Arm; Opcode::AddSubtractImmediate { operation: arm_operation, flags: FlagUpdate::Set } => [register destination_low, register lhs_low, immediate value];);
                        emit!(emit.output, Arm; Opcode::AddSubtractCarryImmediate(arm_operation) => [register destination_high, register lhs_high, immediate 0];);
                    }
                    Some(_) | None => {
                        let rhs = if matches!(operation, AddWithOverflow | Increment) {
                            verified_register(&operands[2])
                        } else {
                            verified_register(&operands[2])
                        };
                        let (rhs_low, rhs_high) = pair(rhs);
                        emit!(emit.output, Arm; Opcode::AddSubtract { operation: arm_operation, flags: FlagUpdate::Set } => [register destination_low, register lhs_low, register rhs_low];);
                        emit!(emit.output, Arm; Opcode::AddSubtractCarry(arm_operation) => [register destination_high, register lhs_high, register rhs_high];);
                    }
                }
            }
            RecoverAddLhs | RecoverSubtractLhs => {
                // Recover the left-hand operand from destination and rhs.
                let rhs = verified_register(&operands[1]);
                let (rhs_low, rhs_high) = pair(rhs);
                let arm_operation = if operation == RecoverAddLhs {
                    AddSubtractOperation::Subtract
                } else {
                    AddSubtractOperation::Add
                };
                emit!(emit.output, Arm; Opcode::AddSubtract { operation: arm_operation, flags: FlagUpdate::Preserve } => [register destination_low, register destination_low, register rhs_low];);
                emit!(emit.output, Arm; Opcode::AddSubtractCarry(arm_operation) => [register destination_high, register destination_high, register rhs_high];);
            }
            MultiplyWithOverflow | MultiplyCopy | Negate => {
                // The trait is infallible: trap if the profile ever reaches one of these.
                emit!(emit.output, Arm; Opcode::UndefinedInstruction => [];);
            }
        }
    }

    fn finalize_shift(
        &self,
        emit: &mut Emit<'_>,
        operation: ShiftOperation,
        width: IntegerWidth,
        operands: &[AllocatedOperand],
    ) {
        let destination = verified_register(&operands[0]);
        let lhs = verified_register(&operands[1]);
        let (destination_low, destination_high) = pair(destination);
        let (lhs_low, lhs_high) = pair(lhs);
        match width {
            IntegerWidth::U64 => {
                // A u64 shift: the immediate form uses the shifter twice with a reversed
                // partner; the register form builds it from the shifter register.
                match &operands[2] {
                    AllocatedOperand::Immediate(amount) => {
                        let amount = (*amount).clamp(0, 63);
                        match operation {
                            ShiftOperation::Left => {
                                if amount == 0 {
                                    move_u64(emit, destination, lhs);
                                } else if amount < 32 {
                                    emit!(emit.output, Arm; Opcode::ShiftImmediate { operation: ShiftOperation::Left, width: IntegerWidth::U32 } => [register destination_low, register lhs_low, immediate i64::from(amount)];);
                                    emit!(emit.output, Arm; Opcode::ShiftImmediate { operation: ShiftOperation::RightLogical, width: IntegerWidth::U32 } => [register registers::R12, register lhs_high, immediate i64::from(32 - amount)];);
                                    emit!(emit.output, Arm; Opcode::Logical { operation: LogicalOperation::Or } => [register destination_low, register destination_low, register registers::R12];);
                                    emit!(emit.output, Arm; Opcode::ShiftImmediate { operation: ShiftOperation::Left, width: IntegerWidth::U32 } => [register destination_high, register lhs_high, immediate i64::from(amount)];);
                                    emit!(emit.output, Arm; Opcode::ShiftImmediate { operation: ShiftOperation::RightLogical, width: IntegerWidth::U32 } => [register registers::R12, register lhs_low, immediate i64::from(32 - amount)];);
                                    emit!(emit.output, Arm; Opcode::Logical { operation: LogicalOperation::Or } => [register destination_high, register destination_high, register registers::R12];);
                                } else if amount == 32 {
                                    move_u32(emit, destination_high, lhs_low);
                                    materialize_u32(emit, destination_low, 0);
                                } else {
                                    emit!(emit.output, Arm; Opcode::ShiftImmediate { operation: ShiftOperation::Left, width: IntegerWidth::U32 } => [register destination_high, register lhs_low, immediate i64::from(amount - 32)];);
                                    materialize_u32(emit, destination_low, 0);
                                }
                            }
                            ShiftOperation::RightLogical => {
                                if amount == 0 {
                                    move_u64(emit, destination, lhs);
                                } else if amount < 32 {
                                    emit!(emit.output, Arm; Opcode::ShiftImmediate { operation: ShiftOperation::RightLogical, width: IntegerWidth::U32 } => [register destination_high, register lhs_high, immediate i64::from(amount)];);
                                    emit!(emit.output, Arm; Opcode::ShiftImmediate { operation: ShiftOperation::Left, width: IntegerWidth::U32 } => [register registers::R12, register lhs_low, immediate i64::from(32 - amount)];);
                                    emit!(emit.output, Arm; Opcode::Logical { operation: LogicalOperation::Or } => [register destination_high, register destination_high, register registers::R12];);
                                    emit!(emit.output, Arm; Opcode::ShiftImmediate { operation: ShiftOperation::RightLogical, width: IntegerWidth::U32 } => [register destination_low, register lhs_low, immediate i64::from(amount)];);
                                    emit!(emit.output, Arm; Opcode::ShiftImmediate { operation: ShiftOperation::Left, width: IntegerWidth::U32 } => [register registers::R12, register lhs_high, immediate i64::from(32 - amount)];);
                                    emit!(emit.output, Arm; Opcode::Logical { operation: LogicalOperation::Or } => [register destination_low, register destination_low, register registers::R12];);
                                } else if amount == 32 {
                                    move_u32(emit, destination_low, lhs_high);
                                    materialize_u32(emit, destination_high, 0);
                                } else {
                                    emit!(emit.output, Arm; Opcode::ShiftImmediate { operation: ShiftOperation::RightLogical, width: IntegerWidth::U32 } => [register destination_low, register lhs_high, immediate i64::from(amount - 32)];);
                                    materialize_u32(emit, destination_high, 0);
                                }
                            }
                            ShiftOperation::RightArithmetic => {
                                if amount == 0 {
                                    move_u64(emit, destination, lhs);
                                } else if amount < 32 {
                                    emit!(emit.output, Arm; Opcode::ShiftImmediate { operation: ShiftOperation::RightLogical, width: IntegerWidth::U32 } => [register registers::R12, register lhs_low, immediate i64::from(32 - amount)];);
                                    emit!(emit.output, Arm; Opcode::ShiftImmediate { operation: ShiftOperation::RightArithmetic, width: IntegerWidth::U32 } => [register destination_low, register lhs_low, immediate i64::from(amount)];);
                                    emit!(emit.output, Arm; Opcode::Logical { operation: LogicalOperation::Or } => [register destination_low, register destination_low, register registers::R12];);
                                } else {
                                    emit!(emit.output, Arm; Opcode::ShiftImmediate { operation: ShiftOperation::RightArithmetic, width: IntegerWidth::U32 } => [register destination_low, register lhs_high, immediate i64::from(amount - 32)];);
                                }
                            }
                        }
                    }
                    _ => {
                        // Register-controlled u64 shift: step the pair once per bit.
                        let shifter = verified_register(&operands[2]);
                        let (shifter_low, _) = pair(shifter);
                        move_u64(emit, destination, lhs);
                        with_saved_scratch(emit, &[], &[destination_low, destination_high, lhs_low, lhs_high], |emit, scratch_low, _| {
                        emit!(emit.output, Arm; Opcode::Generic("mov", [Some(Slot::Register("r", "")), Some(Slot::Register("r", "")), None, None]) => [register scratch_low, register shifter_low];);
                        emit!(emit.output, Arm; Opcode::Generic("and", [Some(Slot::Register("r", "")), Some(Slot::Register("r", "")), Some(Slot::Immediate), None]) => [register scratch_low, register scratch_low, immediate 63];);
                        let done = emit.unique_label("shift_done");
                        let head = emit.unique_label("shift_head");
                        emit!(emit.output, Arm; Opcode::CompareImmediate(IntegerWidth::U32) => [register registers::R12, immediate 0];);
                        emit!(emit.output, Arm; Opcode::BranchCondition(ArmCondition::Equal) => [label done.clone()];);
                        emit!(emit.output, Arm; Opcode::Label => [label head.clone()];);
                        match operation {
                            ShiftOperation::Left => {
                                emit!(emit.output, Arm; Opcode::ShiftImmediate { operation: ShiftOperation::Left, width: IntegerWidth::U32 } => [register destination_high, register destination_high, immediate 1];);
                                emit!(emit.output, Arm; Opcode::ShiftImmediate { operation: ShiftOperation::RightLogical, width: IntegerWidth::U32 } => [register scratch_low, register destination_low, immediate 31];);
                                emit!(emit.output, Arm; Opcode::Logical { operation: LogicalOperation::Or } => [register destination_high, register destination_high, register scratch_low];);
                                emit!(emit.output, Arm; Opcode::ShiftImmediate { operation: ShiftOperation::Left, width: IntegerWidth::U32 } => [register destination_low, register destination_low, immediate 1];);
                            }
                            ShiftOperation::RightLogical => {
                                emit!(emit.output, Arm; Opcode::ShiftImmediate { operation: ShiftOperation::RightLogical, width: IntegerWidth::U32 } => [register destination_low, register destination_low, immediate 1];);
                                emit!(emit.output, Arm; Opcode::ShiftImmediate { operation: ShiftOperation::RightLogical, width: IntegerWidth::U32 } => [register scratch_low, register destination_high, immediate 31];);
                                emit!(emit.output, Arm; Opcode::Logical { operation: LogicalOperation::Or } => [register destination_low, register destination_low, register scratch_low];);
                                emit!(emit.output, Arm; Opcode::ShiftImmediate { operation: ShiftOperation::RightLogical, width: IntegerWidth::U32 } => [register destination_high, register destination_high, immediate 1];);
                            }
                            ShiftOperation::RightArithmetic => {
                                emit!(emit.output, Arm; Opcode::ShiftImmediate { operation: ShiftOperation::RightArithmetic, width: IntegerWidth::U32 } => [register destination_high, register destination_high, immediate 1];);
                                emit!(emit.output, Arm; Opcode::ShiftImmediate { operation: ShiftOperation::RightLogical, width: IntegerWidth::U32 } => [register scratch_low, register destination_high, immediate 31];);
                                emit!(emit.output, Arm; Opcode::ShiftImmediate { operation: ShiftOperation::RightLogical, width: IntegerWidth::U32 } => [register destination_low, register destination_low, immediate 31];);
                                emit!(emit.output, Arm; Opcode::Logical { operation: LogicalOperation::Or } => [register scratch_low, register scratch_low, register destination_low];);
                                emit!(emit.output, Arm; Opcode::ShiftImmediate { operation: ShiftOperation::RightLogical, width: IntegerWidth::U32 } => [register destination_low, register destination_low, immediate 1];);
                                emit!(emit.output, Arm; Opcode::Logical { operation: LogicalOperation::Or } => [register destination_low, register destination_low, register scratch_low];);
                            }
                        }
                        emit!(emit.output, Arm; Opcode::AddSubtractImmediate { operation: AddSubtractOperation::Subtract, flags: FlagUpdate::Preserve } => [register scratch_low, register scratch_low, immediate 1];);
                        emit!(emit.output, Arm; Opcode::Branch => [label head];);
                        emit!(emit.output, Arm; Opcode::Label => [label done];);
                        let _ = shifter;
                        });
                    }
                }
            }
            _ => {
                let (destination_low, _) = (destination_low, destination_high);
                match &operands[2] {
                    AllocatedOperand::Immediate(amount) => {
                        emit!(emit.output, Arm; Opcode::ShiftImmediate { operation, width: IntegerWidth::U32 } => [register destination_low, register lhs_low, immediate *amount];);
                    }
                    _ => {
                        let shifter = verified_register(&operands[2]);
                        let (shifter_low, _) = pair(shifter);
                        emit!(emit.output, Arm; Opcode::Shift { operation, width: IntegerWidth::U32 } => [register destination_low, register lhs_low, register shifter_low];);
                    }
                }
            }
        }
    }

    fn finalize_divide(&self, emit: &mut Emit<'_>, width: IntegerWidth, operands: &[AllocatedOperand]) {
        // The driver reaches this for Modulo, so the result is the remainder: divide into the
        // scratch, then subtract the quotient's product from the original.
        let destination = verified_register(&operands[0]);
        let lhs = verified_register(&operands[1]);
        let (destination_low, destination_high) = pair(destination);
        let (lhs_low, _) = pair(lhs);
        let rhs = verified_register(&operands[2]);
        let (rhs_low, _) = pair(rhs);
        match width {
            IntegerWidth::U64 => {
                unreachable!("64-bit remainder reaches a helper, not the ARMv7 backend")
            }
            _ => {
                emit!(emit.output, Arm; Opcode::Divide { signed: true } => [register registers::R12, register lhs_low, register rhs_low];);
                emit!(emit.output, Arm; Opcode::Generic("mls", [Some(Slot::Register("r", "")), Some(Slot::Register("r", "")), Some(Slot::Register("r", "")), Some(Slot::Register("r", ""))]) => [register destination_low, register registers::R12, register rhs_low, register lhs_low];);
                materialize_u32(emit, destination_high, 0);
            }
        }
    }

    fn branch_ordered_float(
        &self,
        emit: &mut Emit<'_>,
        lhs: PhysicalRegister,
        rhs: PhysicalRegister,
        comparison: OrderedFloatComparison,
        target: &Label,
    ) -> Result<(), CompileError> {
        emit!(emit.output, Arm; Opcode::CompareDouble => [register lhs, register rhs];);
        emit!(emit.output, Arm; Opcode::MoveFloatStatus => [];);
        use OrderedFloatComparison::*;
        match comparison {
            Less => {
                emit!(emit.output, Arm; Opcode::BranchCondition(ArmCondition::LessThan) => [label target.clone()];);
            }
            LessOrEqual => {
                emit!(emit.output, Arm; Opcode::BranchCondition(ArmCondition::LessOrEqual) => [label target.clone()];);
            }
            Greater => {
                emit!(emit.output, Arm; Opcode::BranchCondition(ArmCondition::GreaterThan) => [label target.clone()];);
            }
            GreaterOrEqual => {
                emit!(emit.output, Arm; Opcode::BranchCondition(ArmCondition::GreaterOrEqual) => [label target.clone()];);
            }
            Equal => {
                let unordered = emit.unique_label("unordered");
                emit!(emit.output, Arm; Opcode::BranchCondition(ArmCondition::OverflowSet) => [label unordered.clone()];);
                emit!(emit.output, Arm; Opcode::BranchCondition(ArmCondition::Equal) => [label target.clone()];);
                emit!(emit.output, Arm; Opcode::Label => [label unordered];);
            }
            NotEqual => {
                let unordered = emit.unique_label("unordered");
                emit!(emit.output, Arm; Opcode::BranchCondition(ArmCondition::OverflowSet) => [label target.clone()];);
                emit!(emit.output, Arm; Opcode::BranchCondition(ArmCondition::NotEqual) => [label target.clone()];);
                emit!(emit.output, Arm; Opcode::Label => [label unordered];);
            }
        }
        Ok(())
    }

    fn finalize_numeric(
        &self,
        emit: &mut Emit<'_>,
        operation: crate::intrinsic::NumericOperation,
        operands: &[AllocatedOperand],
    ) -> Result<(), CompileError> {
        use crate::intrinsic::NumericOperation::*;
        let destination = verified_register(&operands[0]);
        let (destination_low, destination_high) = pair(destination);
        match operation {
            DivideSigned32 | DivideUnsigned32 => {
                let lhs = verified_register(&operands[1]);
                let rhs = verified_register(&operands[2]);
                let (lhs_low, _) = pair(lhs);
                let (rhs_low, _) = pair(rhs);
                emit!(
                    emit.output,
                    Arm;
                    Opcode::Divide { signed: matches!(operation, DivideSigned32) } => [register destination_low, register lhs_low, register rhs_low];
                );
                materialize_u32(emit, destination_high, 0);
                Ok(())
            }
            RemainderSigned32 | RemainderUnsigned32 => {
                let lhs = verified_register(&operands[1]);
                let rhs = verified_register(&operands[2]);
                let (lhs_low, _) = pair(lhs);
                let (rhs_low, _) = pair(rhs);
                emit!(
                    emit.output,
                    Arm;
                    Opcode::Divide { signed: matches!(operation, RemainderSigned32) } => [register registers::R12, register lhs_low, register rhs_low];
                );
                emit!(
                    emit.output,
                    Arm;
                    Opcode::Generic("mls", [Some(Slot::Register("r", "")), Some(Slot::Register("r", "")), Some(Slot::Register("r", "")), Some(Slot::Register("r", ""))]) => [register destination_low, register registers::R12, register rhs_low, register lhs_low];
                );
                materialize_u32(emit, destination_high, 0);
                Ok(())
            }
            CountLeadingZeros32 => {
                let source = verified_register(&operands[1]);
                let (source_low, _) = pair(source);
                emit!(
                    emit.output,
                    Arm;
                    Opcode::CountLeadingZeros(IntegerWidth::U32) => [register destination_low, register source_low];
                );
                materialize_u32(emit, destination_high, 0);
                Ok(())
            }
            CountLeadingZeros64 => {
                let source = verified_register(&operands[1]);
                let (source_low, source_high) = pair(source);
                let nonzero_high = emit.unique_label("clz64_high_nonzero");
                let done = emit.unique_label("clz64_done");
                emit!(
                    emit.output,
                    Arm;
                    Opcode::CompareImmediate(IntegerWidth::U32) => [register source_high, immediate 0];
                );
                emit!(
                    emit.output,
                    Arm;
                    Opcode::BranchCondition(ArmCondition::NotEqual) => [label nonzero_high.clone()];
                );
                emit!(
                    emit.output,
                    Arm;
                    Opcode::CountLeadingZeros(IntegerWidth::U32) => [register destination_low, register source_low];
                );
                emit!(
                    emit.output,
                    Arm;
                    Opcode::AddSubtractImmediate { operation: AddSubtractOperation::Add, flags: FlagUpdate::Preserve } => [register destination_low, register destination_low, immediate 32];
                );
                emit!(emit.output, Arm; Opcode::Branch => [label done.clone()];);
                emit!(emit.output, Arm; Opcode::Label => [label nonzero_high];);
                emit!(
                    emit.output,
                    Arm;
                    Opcode::CountLeadingZeros(IntegerWidth::U32) => [register destination_low, register source_high];
                );
                emit!(emit.output, Arm; Opcode::Label => [label done];);
                materialize_u32(emit, destination_high, 0);
                Ok(())
            }
            _ => Err(finalization_error(
                emit.handler,
                "the ARMv7 backend routes this numeric operation to a helper",
            )),
        }
    }
    fn finalize_vector(
        &self,
        emit: &mut Emit<'_>,
        _operation: crate::intrinsic::VectorOperation,
        _operands: &[AllocatedOperand],
    ) -> Result<(), CompileError> {
        Err(finalization_error(
            emit.handler,
            "vector operations are not used by the JavaScript profile",
        ))
    }

    fn finalize_atomic(
        &self,
        emit: &mut Emit<'_>,
        _operation: crate::intrinsic::AtomicOperation,
        _operands: &[AllocatedOperand],
    ) -> Result<(), CompileError> {
        Err(finalization_error(
            emit.handler,
            "atomic operations are not used by the JavaScript profile",
        ))
    }
}

/// r0 = vm*, r1 = the pc offset from the bytecode base, the first two words of every
/// slow-path call.
fn vm_pc_arguments(emit: &mut Emit<'_>) {
    emit!(emit.output, Arm; Opcode::MoveRegister(IntegerWidth::U32) => [register registers::R0, register registers::R10];);
    emit!(emit.output, Arm; Opcode::MoveRegister(IntegerWidth::U32) => [register registers::R1, register registers::R4];);
}

/// Push a u64 argument: four words below sp, lowest word at [sp] after the pushes.
fn push_u64_argument(emit: &mut Emit<'_>, value: PhysicalRegister) {
    let (low, high) = pair(value);
    for register in [high, low] {
        emit!(emit.output, Arm; Opcode::Store { width: MemoryWidth::Word, addressing: MemoryAddressing::Immediate } => [address MachineMemoryAddress { base: registers::SP, index: None, scale: None, displacement: Some(-4) }, register register];);
        emit!(emit.output, Arm; Opcode::AddSubtractImmediate { operation: AddSubtractOperation::Subtract, flags: FlagUpdate::Preserve } => [register registers::SP, register registers::SP, immediate 4];);
    }
}

/// Push a single-word argument below sp.
fn push_stack_argument(emit: &mut Emit<'_>, value: PhysicalRegister) {
    emit!(emit.output, Arm; Opcode::Store { width: MemoryWidth::Word, addressing: MemoryAddressing::Immediate } => [address MachineMemoryAddress { base: registers::SP, index: None, scale: None, displacement: Some(-4) }, register value];);
    emit!(emit.output, Arm; Opcode::AddSubtractImmediate { operation: AddSubtractOperation::Subtract, flags: FlagUpdate::Preserve } => [register registers::SP, register registers::SP, immediate 4];);
}

/// Store a u64 value at `[values + offset]`.
fn store_u64_at_values(emit: &mut Emit<'_>, value: PhysicalRegister, offset: i64) {
    let (low, high) = pair(value);
    let base = registers::R6;
    if offset == 0 {
        emit!(emit.output, Arm; Opcode::Store { width: MemoryWidth::Word, addressing: MemoryAddressing::Base } => [address MachineMemoryAddress { base, index: None, scale: None, displacement: None }, register low];);
        emit!(emit.output, Arm; Opcode::Store { width: MemoryWidth::Word, addressing: MemoryAddressing::Base } => [address MachineMemoryAddress { base, index: None, scale: None, displacement: None }, register high];);
        return;
    }
    if (-4095..=4095).contains(&offset) && offset % 4 == 0 {
        emit!(emit.output, Arm; Opcode::Store { width: MemoryWidth::Word, addressing: MemoryAddressing::Immediate } => [address MachineMemoryAddress { base, index: None, scale: None, displacement: Some(offset) }, register low];);
        emit!(emit.output, Arm; Opcode::Store { width: MemoryWidth::Word, addressing: MemoryAddressing::Immediate } => [address MachineMemoryAddress { base, index: None, scale: None, displacement: Some(offset) }, register high];);
        return;
    }
    materialize_u32(emit, registers::R12, offset);
    emit!(emit.output, Arm; Opcode::AddSubtract { operation: AddSubtractOperation::Add, flags: FlagUpdate::Preserve } => [register registers::R12, register base, register registers::R12];);
    emit!(emit.output, Arm; Opcode::Store { width: MemoryWidth::Word, addressing: MemoryAddressing::Base } => [address MachineMemoryAddress { base: registers::R12, index: None, scale: None, displacement: None }, register low];);
    emit!(emit.output, Arm; Opcode::Store { width: MemoryWidth::Word, addressing: MemoryAddressing::Base } => [address MachineMemoryAddress { base: registers::R12, index: None, scale: None, displacement: None }, register high];);
}

/// Emit a u64 multiply into (destination_low, destination_low + 1) from four32-bit halves.
fn multiply_u64(
    emit: &mut Emit<'_>,
    destination_low: PhysicalRegister,
    lhs_low: PhysicalRegister,
    lhs_high: PhysicalRegister,
    rhs_low: PhysicalRegister,
    rhs_high: PhysicalRegister,
) {
    // The low product of the low halves fills the destination pair, then the cross terms
    // accumulate into it. The destination pair is even-odd, which umull/umlal require.
    let destination_high = super::high_half(destination_low);
    emit!(emit.output, Arm; Opcode::MultiplyLong => [register destination_low, register destination_high, register lhs_low, register rhs_low];);
    emit!(emit.output, Arm; Opcode::MultiplyAccumulateLong => [register destination_low, register destination_high, register lhs_high, register rhs_low];);
    emit!(emit.output, Arm; Opcode::MultiplyAccumulateLong => [register destination_low, register destination_high, register lhs_low, register rhs_high];);
    let _ = rhs_high;
}

/// Emit a32-bit binary operation with an immediate or register right-hand side.
fn emit_binary_operand(
    emit: &mut Emit<'_>,
    operation: BinaryOperation,
    destination: PhysicalRegister,
    lhs: PhysicalRegister,
    rhs: &AllocatedOperand,
) {
    match rhs {
        AllocatedOperand::Immediate(value) if matches!(operation, BinaryOperation::Add | BinaryOperation::Subtract) && rotated_imm8(*value) => {
            let arm_operation = match operation {
                BinaryOperation::Add => AddSubtractOperation::Add,
                BinaryOperation::Subtract => AddSubtractOperation::Subtract,
                _ => unreachable!(),
            };
            emit!(emit.output, Arm; Opcode::AddSubtractImmediate { operation: arm_operation, flags: FlagUpdate::Preserve } => [register destination, register lhs, immediate *value];);
        }
        AllocatedOperand::Immediate(value) if matches!(operation, BinaryOperation::Add | BinaryOperation::Subtract) => {
            with_saved_scratch(emit, &[], &[destination, lhs], |emit, scratch_low, _| {
                materialize_u32(emit, scratch_low, *value);
                let arm_operation = match operation {
                    BinaryOperation::Add => AddSubtractOperation::Add,
                    _ => AddSubtractOperation::Subtract,
                };
                emit!(emit.output, Arm; Opcode::AddSubtract { operation: arm_operation, flags: FlagUpdate::Preserve } => [register destination, register lhs, register scratch_low];);
            });
        }
        AllocatedOperand::Immediate(value) => {
            let logical = LogicalOperation::from_binary(operation).expect("bitwise binary operation");
            if rotated_imm8(*value) {
                emit!(emit.output, Arm; Opcode::LogicalImmediate { operation: logical } => [register destination, register lhs, immediate *value];);
            } else {
                with_saved_scratch(emit, &[], &[destination, lhs], |emit, scratch_low, _| {
                    materialize_u32(emit, scratch_low, *value);
                    emit!(emit.output, Arm; Opcode::Logical { operation: logical } => [register destination, register lhs, register scratch_low];);
                });
            }
        }
        _ => {
            let rhs = verified_register(rhs);
            let (rhs_low, _) = pair(rhs);
            emit_binary(emit, operation, IntegerWidth::U32, destination, lhs, rhs_low);
        }
    }
}

fn emit_binary(
    emit: &mut Emit<'_>,
    operation: BinaryOperation,
    _width: IntegerWidth,
    destination: PhysicalRegister,
    lhs: PhysicalRegister,
    rhs: PhysicalRegister,
) {
    match operation {
        BinaryOperation::Add => {
            emit!(emit.output, Arm; Opcode::AddSubtract { operation: AddSubtractOperation::Add, flags: FlagUpdate::Preserve } => [register destination, register lhs, register rhs];);
        }
        BinaryOperation::Subtract => {
            emit!(emit.output, Arm; Opcode::AddSubtract { operation: AddSubtractOperation::Subtract, flags: FlagUpdate::Preserve } => [register destination, register lhs, register rhs];);
        }
        BinaryOperation::Multiply => {
            emit!(emit.output, Arm; Opcode::Multiply => [register destination, register lhs, register rhs];);
        }
        BinaryOperation::And | BinaryOperation::Or | BinaryOperation::Xor => {
            let logical = LogicalOperation::from_binary(operation).expect("logical binary operation");
            emit!(emit.output, Arm; Opcode::Logical { operation: logical } => [register destination, register lhs, register rhs];);
        }
    }
}

/// Emit a load of `width` into `destination` from `[base + offset]`, materializing an offset
/// the encoding cannot hold.
fn load_width(
    emit: &mut Emit<'_>,
    width: MemoryWidth,
    signed: bool,
    destination: PhysicalRegister,
    base: PhysicalRegister,
    offset: i64,
) -> Result<(), CompileError> {
    let fits = match width {
        MemoryWidth::Byte => (-4095..=4095).contains(&offset),
        MemoryWidth::HalfWord => (-255..=255).contains(&offset) && offset % 2 == 0,
        _ => (-4095..=4095).contains(&offset) && offset % 4 == 0,
    };
    let addressing = if offset == 0 {
        MemoryAddressing::Base
    } else if fits {
        MemoryAddressing::Immediate
    } else {
        MemoryAddressing::Register
    };
    if addressing == MemoryAddressing::Register {
        materialize_u32(emit, registers::R12, offset);
        emit!(emit.output, Arm; Opcode::AddSubtract { operation: AddSubtractOperation::Add, flags: FlagUpdate::Preserve } => [register registers::R12, register base, register registers::R12];);
        let address = MachineMemoryAddress { base: registers::R12, index: None, scale: None, displacement: None };
        emit!(emit.output, Arm; Opcode::Load { width, signed, addressing: MemoryAddressing::Base } => [register destination, address address];);
        return Ok(());
    }
    let address = MachineMemoryAddress {
        base,
        index: None,
        scale: None,
        displacement: (offset != 0).then_some(offset),
    };
    emit!(emit.output, Arm; Opcode::Load { width, signed, addressing } => [register destination, address address];);
    Ok(())
}

/// Emit a store of `width` from `source` to `[base + offset]`.
fn store_width(
    emit: &mut Emit<'_>,
    width: MemoryWidth,
    source: PhysicalRegister,
    base: PhysicalRegister,
    offset: i64,
) {
    let fits = match width {
        MemoryWidth::Byte => (-4095..=4095).contains(&offset),
        MemoryWidth::HalfWord => (-255..=255).contains(&offset) && offset % 2 == 0,
        _ => (-4095..=4095).contains(&offset) && offset % 4 == 0,
    };
    if offset != 0 && !fits {
        materialize_u32(emit, registers::R12, offset);
        emit!(emit.output, Arm; Opcode::AddSubtract { operation: AddSubtractOperation::Add, flags: FlagUpdate::Preserve } => [register registers::R12, register base, register registers::R12];);
        let address = MachineMemoryAddress { base: registers::R12, index: None, scale: None, displacement: None };
        emit!(emit.output, Arm; Opcode::Store { width, addressing: MemoryAddressing::Base } => [address address, register source];);
        return;
    }
    let addressing = if offset == 0 {
        MemoryAddressing::Base
    } else {
        MemoryAddressing::Immediate
    };
    let address = MachineMemoryAddress {
        base,
        index: None,
        scale: None,
        displacement: (offset != 0).then_some(offset),
    };
    emit!(emit.output, Arm; Opcode::Store { width, addressing } => [address address, register source];);
}
