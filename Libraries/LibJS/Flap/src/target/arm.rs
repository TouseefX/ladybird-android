/*
 * Copyright (c) 2026-present, the Ladybird developers.
 *
 * SPDX-License-Identifier: BSD-2-Clause
 */

//! The ARMv7 target: opcode selection and assembly emission.
//!
//! Register conventions come from `registers::ARM_REGS`: the interpreter's pinned state lives in
//! r4-r11 and sp, and the allocator draws from r0-r3, r12 and lr, so the caller-saved set is the
//! whole allocatable pool and a C++ call kills every live value. Every general-purpose virtual is
//! a pair of registers: a u64 -- the width the interpreter's values are made of -- occupies rN and
//! rN+1 with the low half first, and the pair bases the allocator hands out are even-odd pairs
//! (r0:r1, r2:r3, r12:lr) so that ldrd/strd/umull may name them directly. The u32 half of a value
//! lives in the low register of its pair. r10 holds the VM* across calls, d8 holds the canonical
//! NaN bits, and r12 doubles as the instruction-expansion scratch the descriptions declare.

use super::description::OperandKind::{
    FprIn as FR, FuncSymbol as F, GprIn as R, Imm as I, Label as L, Memory as A, RegisterIn as AR,
};
use super::description::{
    BinaryOperation, FloatBinaryOperation, FloatConversion as IntrinsicFloatConversion, IntegerWidth, MemoryOperation,
    MemoryWidth, Operation, ShiftOperation,
};
use super::emitter::{
    SimpleInstruction, SimpleOperand, emit_file_header, emit_handlers, emit_label, emit_program,
    emit_simple_instruction, integer, native, simple, w, word,
};
use super::ir::{
    MachineFunction as Handler, MachineInstruction, MachineMemoryAddress, MachineOperand as Operand,
    MachineProgram as Program, RuntimeConstants,
};
use super::machine_verify::{define_machine_opcodes, operands_match};
use super::registers::{PhysicalRegister, arm as registers};
use crate::frontend::layout::KnownLayoutConstant;
use crate::runtime_interface::{BREAKPOINT_CHECK, FALLBACK_HANDLER};
use crate::{Architecture, CompileOptions, ObjectFormat};
use std::fmt::Write;

pub(crate) mod finalize;

#[derive(Debug, Clone, Copy, PartialEq, Eq, Hash)]
pub(crate) enum AddSubtractOperation {
    Add,
    Subtract,
}

#[derive(Debug, Clone, Copy, PartialEq, Eq, Hash)]
pub(crate) enum FlagUpdate {
    Preserve,
    Set,
}

#[derive(Debug, Clone, Copy, PartialEq, Eq, Hash)]
pub(crate) enum LogicalOperation {
    And,
    Or,
    Xor,
}

impl LogicalOperation {
    pub(crate) fn from_binary(operation: BinaryOperation) -> Option<Self> {
        match operation {
            BinaryOperation::And => Some(Self::And),
            BinaryOperation::Or => Some(Self::Or),
            BinaryOperation::Xor => Some(Self::Xor),
            BinaryOperation::Add | BinaryOperation::Subtract | BinaryOperation::Multiply => None,
        }
    }

    fn mnemonic(self) -> &'static str {
        match self {
            Self::And => "and",
            Self::Or => "orr",
            Self::Xor => "eor",
        }
    }
}

/// An ARM condition code, as the suffix of a conditional instruction or branch.
#[derive(Debug, Clone, Copy, PartialEq, Eq, Hash)]
pub(crate) enum ArmCondition {
    Equal,
    NotEqual,
    CarrySet,
    CarryClear,
    Minus,
    Plus,
    OverflowSet,
    OverflowClear,
    Higher,
    LowerOrSame,
    GreaterOrEqual,
    LessThan,
    GreaterThan,
    LessOrEqual,
}

impl ArmCondition {
    fn suffix(self) -> &'static str {
        match self {
            Self::Equal => "eq",
            Self::NotEqual => "ne",
            Self::CarrySet => "cs",
            Self::CarryClear => "cc",
            Self::Minus => "mi",
            Self::Plus => "pl",
            Self::OverflowSet => "vs",
            Self::OverflowClear => "vc",
            Self::Higher => "hi",
            Self::LowerOrSame => "ls",
            Self::GreaterOrEqual => "ge",
            Self::LessThan => "lt",
            Self::GreaterThan => "gt",
            Self::LessOrEqual => "le",
        }
    }

    pub(crate) fn inverse(self) -> Self {
        match self {
            Self::Equal => Self::NotEqual,
            Self::NotEqual => Self::Equal,
            Self::CarrySet => Self::CarryClear,
            Self::CarryClear => Self::CarrySet,
            Self::Minus => Self::Plus,
            Self::Plus => Self::Minus,
            Self::OverflowSet => Self::OverflowClear,
            Self::OverflowClear => Self::OverflowSet,
            Self::Higher => Self::LowerOrSame,
            Self::LowerOrSame => Self::Higher,
            Self::GreaterOrEqual => Self::LessThan,
            Self::LessThan => Self::GreaterOrEqual,
            Self::GreaterThan => Self::LessOrEqual,
            Self::LessOrEqual => Self::GreaterThan,
        }
    }

    /// Pick between two texts according to this condition, like `select("beq", "bne")`.
    pub(crate) fn select<T>(self, when_true: T, when_false: T) -> T {
        match self {
            Self::Equal | Self::CarrySet | Self::Minus | Self::OverflowSet | Self::Higher | Self::GreaterOrEqual
            | Self::GreaterThan => when_true,
            _ => when_false,
        }
    }
}

/// How an addressing mode encodes its offset.
#[derive(Debug, Clone, Copy, PartialEq, Eq, Hash)]
pub(crate) enum MemoryAddressing {
    /// `[base]`
    Base,
    /// `[base, #offset]`
    Immediate,
    /// `[base, index]`
    Register,
}

#[derive(Debug, Clone, Copy, PartialEq, Eq, Hash)]
pub(crate) enum Slot {
    /// A register's number between a prefix and a suffix, like `r` and `` for r0, or `d` and `` for d0.
    Register(&'static str, &'static str),
    Immediate,
    Literal(&'static str),
}

fn generic_instruction(mnemonic: &'static str, slots: [Option<Slot>; 4]) -> SimpleInstruction {
    let mut operands = [None; 4];
    let mut index = 0;
    for (operand, slot) in operands.iter_mut().zip(slots) {
        *operand = slot.map(|slot| match slot {
            Slot::Register(prefix, suffix) => {
                index += 1;
                SimpleOperand::Register(index - 1, super::emitter::SimpleRegister::Numbered(prefix, suffix))
            }
            Slot::Immediate => {
                index += 1;
                SimpleOperand::HashImmediate(index - 1, false)
            }
            Slot::Literal(text) => SimpleOperand::Literal(text),
        });
    }
    (mnemonic, operands)
}

/// The register holding the high half of a value whose low half is `register`.
///
/// The allocator only ever pairs r0:r1, r2:r3 and r12:lr, so the partner is the next register
/// number in every case.
pub(crate) fn high_half(register: PhysicalRegister) -> PhysicalRegister {
    match register.number() {
        0 => registers::R1,
        1 => registers::R0,
        2 => registers::R3,
        3 => registers::R2,
        12 => registers::LR,
        13 => registers::R12,
        other => unreachable!("arm value register r{other} has no pair partner"),
    }
}

/// Whether an ARMv7 immediate operand of the given range check can encode `value` as an 8-bit
/// rotated immediate (the form `add`, `sub`, `and`, `orr`, `eor`, `cmp`, `tst` and `mov` share).
fn rotated_imm8(value: i64) -> bool {
    let value = value as u32;
    if value == 0 {
        return true;
    }
    // Rotating right by an even amount keeps a run of ones contiguous.
    for rotation in (0..32).step_by(2) {
        let rotated = value.rotate_right(rotation);
        if rotated <= 0xff {
            return true;
        }
    }
    false
}

fn memory_address_is_encodable(width: MemoryWidth, addressing: MemoryAddressing, address: &MachineMemoryAddress) -> bool {
    match addressing {
        MemoryAddressing::Base => address.index.is_none() && address.displacement.is_none() && address.scale.is_none(),
        MemoryAddressing::Immediate => {
            address.index.is_none()
                && address.scale.is_none()
                && address.displacement.is_some_and(|offset| match width {
                    MemoryWidth::Byte => (-4095..=4095).contains(&offset),
                    MemoryWidth::HalfWord => (-255..=255).contains(&offset) && offset % 2 == 0,
                    MemoryWidth::Word | MemoryWidth::Float | MemoryWidth::DoubleWord | MemoryWidth::Double => {
                        (-4095..=4095).contains(&offset) && offset % 4 == 0
                    }
                    MemoryWidth::Vector => (-4095..=4095).contains(&offset) && offset % 4 == 0,
                })
        }
        MemoryAddressing::Register => {
            address.index.is_some() && address.scale.is_none() && address.displacement.is_none()
        }
    }
}

fn load_mnemonic(width: MemoryWidth, signed: bool) -> &'static str {
    match (width, signed) {
        (MemoryWidth::Byte, false) => "ldrb",
        (MemoryWidth::Byte, true) => "ldrsb",
        (MemoryWidth::HalfWord, false) => "ldrh",
        (MemoryWidth::HalfWord, true) => "ldrsh",
        (MemoryWidth::Word | MemoryWidth::Float, false) => "ldr",
        (MemoryWidth::DoubleWord | MemoryWidth::Double, false) => "ldr",
        (MemoryWidth::Vector, false) => "ldr",
        _ => unreachable!("arm load of a signed wide value"),
    }
}

fn store_mnemonic(width: MemoryWidth) -> &'static str {
    match width {
        MemoryWidth::Byte => "strb",
        MemoryWidth::HalfWord => "strh",
        MemoryWidth::Word | MemoryWidth::Float => "str",
        MemoryWidth::DoubleWord | MemoryWidth::Double | MemoryWidth::Vector => "str",
    }
}

fn load_instruction(width: MemoryWidth, signed: bool, addressing: MemoryAddressing) -> SimpleInstruction {
    let mnemonic = load_mnemonic(width, signed);
    match addressing {
        MemoryAddressing::Base => simple!(mnemonic; native(0), SimpleOperand::Resolved(1, "")),
        MemoryAddressing::Immediate | MemoryAddressing::Register => {
            simple!(mnemonic; native(0), SimpleOperand::Resolved(1, ""))
        }
    }
}

fn store_instruction(width: MemoryWidth, addressing: MemoryAddressing) -> SimpleInstruction {
    let mnemonic = store_mnemonic(width);
    match addressing {
        MemoryAddressing::Base => simple!(mnemonic; SimpleOperand::Resolved(0, ""), native(1)),
        MemoryAddressing::Immediate | MemoryAddressing::Register => {
            simple!(mnemonic; SimpleOperand::Resolved(0, ""), native(1))
        }
    }
}

fn add_subtract_mnemonic(operation: AddSubtractOperation, flags: FlagUpdate) -> &'static str {
    match (operation, flags) {
        (AddSubtractOperation::Add, FlagUpdate::Preserve) => "add",
        (AddSubtractOperation::Add, FlagUpdate::Set) => "adds",
        (AddSubtractOperation::Subtract, FlagUpdate::Preserve) => "sub",
        (AddSubtractOperation::Subtract, FlagUpdate::Set) => "subs",
    }
}

fn shift_mnemonic(operation: ShiftOperation) -> &'static str {
    match operation {
        ShiftOperation::Left => "lsl",
        ShiftOperation::RightLogical => "lsr",
        ShiftOperation::RightArithmetic => "asr",
    }
}

define_machine_opcodes! {
    Operand, operands;
    encoding (immediate, shift_fits) {
        let address = |index| {
            let Some(Operand::Address(address)) = operands.get(index) else {
                return None;
            };
            Some(address)
        };
    }
    [Pseudo] => Self::Pseudo => any;
    [Label] => Self::Label => [[L]];
    [Branch] => Self::Branch => [[L]] printing simple!("b"; SimpleOperand::Label(0));
    [BranchRegister] => Self::BranchRegister => [[R]] printing simple!("bx"; native(0));
    [BranchToExit] => Self::BranchToExit => [[]] printing simple!("b"; SimpleOperand::Literal(".Lexit"));
    [BranchLink] => Self::BranchLink => [[F]] encoding {
        matches!(
            operands,
            [Operand::Relocation(relocation)]
                if relocation.kind() == crate::low_ir::RelocationKind::FunctionCall
        )
    } printing simple!("bl"; SimpleOperand::Relocation(0));
    [BranchCondition(ArmCondition)] => Self::BranchCondition(condition) => [[L]] printing simple!(branch_mnemonic(condition); SimpleOperand::Label(0));
    [UndefinedInstruction] => Self::UndefinedInstruction => [[]] printing simple!("udf"; SimpleOperand::Value(0));
    [SetInstructionPointer] => Self::SetInstructionPointer => [[R]] printing simple!("mov"; SimpleOperand::Literal("r4"), word(0));
    [MoveRegister(IntegerWidth)] => Self::MoveRegister(width) => [[R, R]] printing simple!("mov"; integer(0, width), integer(1, width));
    [MoveRegisterConditional(ArmCondition)] => Self::MoveRegisterConditional(condition) => [[R, R]] printing simple!(conditional_mnemonic(condition); integer(0, IntegerWidth::U32), integer(1, IntegerWidth::U32));
    [MoveWideZero] => Self::MoveWideZero => [[R, I]] encoding {
        immediate(1).is_some_and(|value| (0..=u16::MAX as i64).contains(&value))
    } printing simple!("movw"; word(0), SimpleOperand::HashImmediate(1, false));
    [MoveWideKeep] => Self::MoveWideKeep => [[R, I]] encoding {
        immediate(1).is_some_and(|value| (0..=u16::MAX as i64).contains(&value))
    } printing simple!("movt"; word(0), SimpleOperand::HashImmediate(1, false));
    [AddSubtract { operation: AddSubtractOperation, flags: FlagUpdate }] => Self::AddSubtract { operation, flags } => [[R, R, R]] printing simple!(add_subtract_mnemonic(operation, flags); native(0), native(1), native(2));
    [AddSubtractImmediate { operation: AddSubtractOperation, flags: FlagUpdate }] => Self::AddSubtractImmediate { operation, flags } => [[R, R, I]] encoding {
        immediate(2).or_else(|| immediate(1)).is_some_and(rotated_imm8)
    } printing simple!(add_subtract_mnemonic(operation, flags); native(0), native(1), SimpleOperand::HashImmediate(2, false));
    [AddSubtractCarry(AddSubtractOperation)] => Self::AddSubtractCarry(operation) => [[R, R, R]] printing simple!(match operation {
        AddSubtractOperation::Add => "adc",
        AddSubtractOperation::Subtract => "sbc",
    }; native(0), native(1), native(2));
    [AddSubtractCarryImmediate(AddSubtractOperation)] => Self::AddSubtractCarryImmediate(operation) => [[R, R, I]] encoding {
        immediate(2).or_else(|| immediate(1)).is_some_and(rotated_imm8)
    } printing simple!(match operation {
        AddSubtractOperation::Add => "adc",
        AddSubtractOperation::Subtract => "sbc",
    }; native(0), native(1), SimpleOperand::HashImmediate(2, false));
    [Logical { operation: LogicalOperation }] => Self::Logical { operation } => [[R, R, R]] printing simple!(operation.mnemonic(); native(0), native(1), native(2));
    [LogicalImmediate { operation: LogicalOperation }] => Self::LogicalImmediate { operation } => [[R, R, I]] encoding {
        immediate(2).or_else(|| immediate(1)).is_some_and(rotated_imm8)
    } printing simple!(operation.mnemonic(); native(0), native(1), SimpleOperand::HashImmediate(2, false));
    [Multiply] => Self::Multiply => [[R, R, R]] printing simple!("mul"; native(0), native(1), native(2));
    [MultiplyLong] => Self::MultiplyLong => [[R, R, R, R]] printing simple!("umull"; native(0), native(1), native(2), native(3));
    [MultiplyAccumulateLong] => Self::MultiplyAccumulateLong => [[R, R, R, R]] printing simple!("umlal"; native(0), native(1), native(2), native(3));
    [Divide { signed: bool }] => Self::Divide { signed } => [[R, R, R]] printing simple!(if signed { "sdiv" } else { "udiv" }; native(0), native(1), native(2));
    [CompareRegister(IntegerWidth)] => Self::CompareRegister(width) => [[R, R]] printing simple!("cmp"; integer(0, width), integer(1, width));
    [CompareImmediate(IntegerWidth)] => Self::CompareImmediate(width) => [[R, I]] encoding {
        immediate(1).is_some_and(rotated_imm8)
    } printing simple!("cmp"; integer(0, width), SimpleOperand::HashImmediate(1, false));
    [TestImmediate] => Self::TestImmediate => [[R, I]] encoding {
        immediate(1).is_some_and(rotated_imm8)
    } printing simple!("tst"; native(0), SimpleOperand::HashImmediate(1, false));
    [Negate] => Self::Negate => [[R]];
    [BitwiseNot(IntegerWidth)] => Self::BitwiseNot(width) => [[R]] printing simple!("mvn"; integer(0, width), integer(0, width));
    [SignExtend32To64] => Self::SignExtend32To64 => [[R, R]];
    [Shift { operation: ShiftOperation, width: IntegerWidth }] => Self::Shift { operation, width } => [[R, R, R]] encoding {
        matches!(width, IntegerWidth::U32 | IntegerWidth::U64)
    } printing simple!(shift_mnemonic(operation); integer(0, width), integer(1, width), integer(2, width));
    [ShiftImmediate { operation: ShiftOperation, width: IntegerWidth }] => Self::ShiftImmediate { operation, width } => [[R, R, I]] encoding {
        matches!(width, IntegerWidth::U32 | IntegerWidth::U64)
            && immediate(2).is_some_and(|value| (0..32).contains(&value))
    } printing simple!(shift_mnemonic(operation); integer(0, width), integer(1, width), SimpleOperand::HashImmediate(2, false));
    [Load { width: MemoryWidth, signed: bool, addressing: MemoryAddressing }] => opcode @ Self::Load { width, signed, addressing } => {
        match opcode {
            Self::Load { width: MemoryWidth::Float | MemoryWidth::Double | MemoryWidth::Vector, .. } => operands_match(operands, &[FR, A]),
            _ => operands_match(operands, &[R, A]),
        }
    } encoding {
        let Self::Load { width, signed, addressing } = opcode else { unreachable!() };
        (!signed || !matches!(width, MemoryWidth::DoubleWord | MemoryWidth::Float | MemoryWidth::Double | MemoryWidth::Vector))
            && address(1).is_some_and(|address| memory_address_is_encodable(width, addressing, address))
    } printing load_instruction(width, signed, addressing);
    [Store { width: MemoryWidth, addressing: MemoryAddressing }] => opcode @ Self::Store { width, addressing } => {
        match opcode {
            Self::Store { width: MemoryWidth::Float | MemoryWidth::Double | MemoryWidth::Vector, .. } => operands_match(operands, &[A, FR]),
            _ => operands_match(operands, &[A, R]),
        }
    } encoding {
        let Self::Store { width, addressing } = opcode else { unreachable!() };
        address(0).is_some_and(|address| memory_address_is_encodable(width, addressing, address))
    } printing store_instruction(width, addressing);
    [MoveFloatBits] => Self::MoveFloatBits => [[AR, AR]];
    [MoveVector] => Self::MoveVector => [[FR, FR]] printing simple!("vmov"; native(0), native(1));
    [CompareDouble] => Self::CompareDouble => [[FR, FR]] printing simple!("vcmp.f64"; native(0), native(1));
    [MoveFloatStatus] => Self::MoveFloatStatus => [[]] printing simple!("vmrs"; SimpleOperand::Literal("APSR_nzcv"), SimpleOperand::Literal("fpscr"));
    [FloatArithmetic(FloatBinaryOperation)] => Self::FloatArithmetic(operation) => [[FR, FR, FR]] printing simple!(match operation {
        FloatBinaryOperation::Add => "vadd.f64",
        FloatBinaryOperation::Subtract => "vsub.f64",
        FloatBinaryOperation::Multiply => "vmul.f64",
        FloatBinaryOperation::Divide => "vdiv.f64",
    }; native(0), native(1), native(2));
    [FloatUnarySqrt] => Self::FloatUnarySqrt => [[FR, FR]] printing simple!("vsqrt.f64"; native(0), native(1));
    [FloatConversion(IntrinsicFloatConversion)] => Self::FloatConversion(conversion) => {
        match conversion {
            IntrinsicFloatConversion::Int32ToFloat64 | IntrinsicFloatConversion::Uint32ToFloat64
            | IntrinsicFloatConversion::Int64ToFloat64 => operands_match(operands, &[FR, R]),
            IntrinsicFloatConversion::Float32ToFloat64 | IntrinsicFloatConversion::Float64ToFloat32 => {
                operands_match(operands, &[FR, FR])
            }
            IntrinsicFloatConversion::Float64ToInt32 | IntrinsicFloatConversion::Float64ToInt64
            | IntrinsicFloatConversion::JavaScriptToInt32 => operands_match(operands, &[R, FR]),
        }
    } printing match conversion {
        IntrinsicFloatConversion::Int32ToFloat64 => simple!("vcvt.f64.s32"; native(0), word(1)),
        IntrinsicFloatConversion::Uint32ToFloat64 => simple!("vcvt.f64.u32"; native(0), word(1)),
        IntrinsicFloatConversion::Int64ToFloat64 => simple!("vcvt.f64.s64"; native(0), native(1)),
        IntrinsicFloatConversion::Float32ToFloat64 => simple!("vcvt.f64.f32"; native(0), native(1)),
        IntrinsicFloatConversion::Float64ToFloat32 => simple!("vcvt.f32.f64"; native(0), native(1)),
        IntrinsicFloatConversion::Float64ToInt32 => simple!("vcvt.s32.f64"; word(0), native(1)),
        IntrinsicFloatConversion::Float64ToInt64 => simple!("vcvt.s64.f64"; native(0), native(1)),
        IntrinsicFloatConversion::JavaScriptToInt32 => simple!("vcvt.s32.f64"; word(0), native(1)),
    };
    [DecompressCellPointer] => Self::DecompressCellPointer => [[R, R]];
    [Generic(&'static str, [Option<Slot>; 4])] => Self::Generic(mnemonic, slots) => any printing generic_instruction(mnemonic, slots);
}

fn branch_mnemonic(condition: ArmCondition) -> &'static str {
    match condition {
        ArmCondition::Equal => "beq",
        ArmCondition::NotEqual => "bne",
        ArmCondition::CarrySet => "bcs",
        ArmCondition::CarryClear => "bcc",
        ArmCondition::Minus => "bmi",
        ArmCondition::Plus => "bpl",
        ArmCondition::OverflowSet => "bvs",
        ArmCondition::OverflowClear => "bvc",
        ArmCondition::Higher => "bhi",
        ArmCondition::LowerOrSame => "bls",
        ArmCondition::GreaterOrEqual => "bge",
        ArmCondition::LessThan => "blt",
        ArmCondition::GreaterThan => "bgt",
        ArmCondition::LessOrEqual => "ble",
    }
}

fn conditional_mnemonic(condition: ArmCondition) -> &'static str {
    match condition {
        ArmCondition::Equal => "moveq",
        ArmCondition::NotEqual => "movne",
        ArmCondition::CarrySet => "movcs",
        ArmCondition::CarryClear => "movcc",
        ArmCondition::Minus => "movmi",
        ArmCondition::Plus => "movpl",
        ArmCondition::OverflowSet => "movvs",
        ArmCondition::OverflowClear => "movvc",
        ArmCondition::Higher => "movhi",
        ArmCondition::LowerOrSame => "movls",
        ArmCondition::GreaterOrEqual => "movge",
        ArmCondition::LessThan => "movlt",
        ArmCondition::GreaterThan => "movgt",
        ArmCondition::LessOrEqual => "movle",
    }
}

impl Opcode {
    pub(crate) fn select_for_operands(
        operation: super::description::Operation,
        operands: &[super::ir::Operand],
    ) -> Self {
        match operation {
            Operation::Branch(_)
            | Operation::Control(crate::intrinsic::ControlOperation::JumpLabel)
            | Operation::Control(crate::intrinsic::ControlOperation::Exit) => Self::Branch,
            Operation::UnboxInt32 => Self::SignExtend32To64,
            Operation::Negate => Self::Negate,
            Operation::Not(width) => Self::BitwiseNot(width),
            Operation::Memory(MemoryOperation::Load {
                width,
                signed,
                address,
            }) => {
                let addressing = match address {
                    super::description::MemoryOperand::Base(base) => {
                        if operands[1].register() == Some(*base) {
                            MemoryAddressing::Base
                        } else {
                            MemoryAddressing::Register
                        }
                    }
                    super::description::MemoryOperand::Offset { base, offset } => {
                        if operands[1].register() == Some(*base) && (0..4095).contains(offset) {
                            MemoryAddressing::Immediate
                        } else {
                            MemoryAddressing::Register
                        }
                    }
                    super::description::MemoryOperand::Indexed { base, index } => {
                        if operands[1].register() == Some(*base)
                            && operands[2].register() == Some(*index)
                        {
                            MemoryAddressing::Register
                        } else {
                            MemoryAddressing::Base
                        }
                    }
                };
                Opcode::Load {
                    width: *width,
                    signed: *signed,
                    addressing,
                }
            }
            Operation::Memory(MemoryOperation::Store(width)) => {
                let addressing = match &operands[0] {
                    super::ir::Operand::Address(address) if address.index.is_none() && address.displacement.is_some() => {
                        MemoryAddressing::Immediate
                    }
                    super::ir::Operand::Address(_) => MemoryAddressing::Base,
                    _ => MemoryAddressing::Register,
                };
                Opcode::Store {
                    width: *width,
                    addressing,
                }
            }
            Operation::Move(_) => {
                // A zero constant becomes a wide-zero move; anything else is a register move.
                match operands.get(1) {
                    Some(super::ir::Operand::Immediate(value)) if *value == 0 => Opcode::MoveWideZero,
                    Some(super::ir::Operand::Immediate(_)) => Opcode::MoveWideKeep,
                    _ => Opcode::MoveRegister(IntegerWidth::U64),
                }
            }
            Operation::Compare { .. } => match operands.get(1) {
                Some(super::ir::Operand::Immediate(_)) => Opcode::CompareImmediate(IntegerWidth::U32),
                _ => Opcode::CompareRegister(IntegerWidth::U32),
            },
            Operation::Float(_) | Operation::IntegerBinary { .. } | Operation::LoadEffectiveAddress => {
                Self::select(operation)
            }
            Operation::FloatMove => {
                let is_floating_point = |operand: &super::ir::Operand| match operand {
                    super::ir::Operand::VirtualRegister(register) => {
                        register.class() == crate::types::RegisterClass::FloatingPoint
                    }
                    super::ir::Operand::PhysicalRegister(register) => {
                        register.class() == super::registers::RegisterClass::FloatingPoint
                    }
                    _ => false,
                };
                let is_vector = |operand: &super::ir::Operand| {
                    matches!(operand, super::ir::Operand::VirtualRegister(register)
                        if register.class() == crate::types::RegisterClass::Vector)
                };
                if operands.iter().any(is_vector) {
                    Self::MoveVector
                } else if operands.iter().any(is_floating_point) {
                    Self::MoveFloatBits
                } else {
                    Self::MoveRegister(IntegerWidth::U64)
                }
            }
            _ => Self::select(operation),
        }
    }

    pub(crate) fn select(operation: super::description::Operation) -> Self {
        use crate::intrinsic::FloatConversion;
        use crate::intrinsic::FloatUnaryOperation;
        match operation {
            Operation::AssertBranch(branch) => Self::select(Operation::Branch(branch)),
            Operation::AssertFailure => Self::UndefinedInstruction,
            Operation::Label => Self::Label,
            Operation::Control(crate::intrinsic::ControlOperation::JumpLabel) => Self::Branch,
            Operation::Control(crate::intrinsic::ControlOperation::Exit) => Self::BranchToExit,
            Operation::UnboxInt32 => Self::SignExtend32To64,
            Operation::Negate => Self::Negate,
            Operation::Not(width) => Self::BitwiseNot(width),
            Operation::IntegerBinary {
                operation: binary,
                width,
                ..
            } => match binary {
                BinaryOperation::Add => Opcode::AddSubtract {
                    operation: AddSubtractOperation::Add,
                    flags: FlagUpdate::Preserve,
                },
                BinaryOperation::Subtract => Opcode::AddSubtract {
                    operation: AddSubtractOperation::Subtract,
                    flags: FlagUpdate::Preserve,
                },
                BinaryOperation::BitwiseAnd => Opcode::Logical {
                    operation: LogicalOperation::And,
                },
                BinaryOperation::BitwiseOr => Opcode::Logical {
                    operation: LogicalOperation::Or,
                },
                BinaryOperation::BitwiseXor => Opcode::Logical {
                    operation: LogicalOperation::Xor,
                },
                BinaryOperation::Multiply => Opcode::Multiply(*width),
                BinaryOperation::Divide | BinaryOperation::Modulo => Opcode::Divide { signed: true },
                BinaryOperation::Min => Opcode::Pseudo,
                BinaryOperation::Max => Opcode::Pseudo,
                BinaryOperation::Pow => Opcode::Pseudo,
                BinaryOperation::Shift(shift) => Opcode::Shift {
                    operation: *shift,
                    width: *width,
                },
                BinaryOperation::RotateLeft | BinaryOperation::RotateRight => Opcode::Pseudo,
            },
            Operation::Compare { width, .. } => Opcode::CompareRegister(*width),
            Operation::MemoryCompare => Opcode::FloatArithmetic(crate::intrinsic::FloatBinaryOperation::Compare),
            Operation::Float(
                crate::intrinsic::FloatOperation::Unary(FloatUnaryOperation::SquareRoot),
            ) => Opcode::FloatUnarySqrt,
            Operation::Float(crate::intrinsic::FloatOperation::Unary(
                FloatUnaryOperation::Convert(conversion),
            )) => Opcode::FloatConversion(*conversion),
            Operation::Float(_) => Opcode::FloatArithmetic(crate::intrinsic::FloatBinaryOperation::Add),
            Operation::Control(
                crate::intrinsic::ControlOperation::Throw
                | crate::intrinsic::ControlOperation::Halt
                | crate::intrinsic::ControlOperation::Break,
            ) => Opcode::BranchToExit,
            Operation::Memory(MemoryOperation::Load { .. } | MemoryOperation::Store(_))
            | Operation::Move(_)
            | Operation::FloatMove
            | Operation::LoadEffectiveAddress => {
                unreachable!("operand-sensitive operation must use select_for_operands")
            }
            _ => Self::Pseudo,
        }
    }

    pub(crate) fn is_pseudo(self) -> bool {
        matches!(self, Self::Pseudo)
    }
}

fn runtime(program: &Program) -> &RuntimeConstants {
    &program.runtime
}

const ARM_FRAME_SIZE: u32 = 40;

fn emit_handler_alignment(out: &mut String, _fmt: ObjectFormat) {
    w!(out, ".p2align 4");
}

pub(crate) fn generate(program: &Program, options: &CompileOptions) -> String {
    assert_eq!(program.target, options.target);
    assert_eq!(program.target.architecture, Architecture::Arm);
    let mut out = String::new();
    let object_format = program.target.object_format;

    emit_file_header(&mut out, "//", false);
    w!(out, ".syntax unified");
    w!(out, ".arm");
    w!(out);

    emit_program(
        out,
        program,
        "    ",
        |out| generate_entry_point(out, program, object_format),
        |out| generate_fallback_handler(out, program, object_format),
        |out| {
            emit_handlers(
                out,
                program,
                "//",
                |out, _| emit_handler_alignment(out, object_format),
                emit_instruction,
                |_| {},
            )
        },
        |out| generate_exit_point(out, object_format),
    )
}

/// The VM register: r10 keeps the VM* across calls the way AArch64 keeps it in x20.
const VM_REGISTER: &str = "r10";

fn generate_exit_point(out: &mut String, _fmt: ObjectFormat) {
    w!(out, ".Lexit:");
    w!(out, "    add sp, r11, #4");
    w!(out, "    pop {{r4-r11, pc}}");
    w!(out);
}

/// The entry point of the JavaScript interpreter:
/// `void js_interpreter(u8 const* bytecode, u32 entry_point, Value* values, VM* vm)`.
///
/// AAPCS: r0=bytecode, r1=entry_point, r2=values, r3=vm. The frame saves r4-r11 and lr, r11
/// becomes the frame pointer, and the pinned interpreter registers take up r4 (pc), r5 (pb),
/// r6 (values), r7 (exec_ctx), r8 (dispatch), r9 (heap region base), with r10 holding the VM*.
fn generate_entry_point(out: &mut String, program: &Program, _fmt: ObjectFormat) {
    let runtime = runtime(program);
    w!(out, "    push {{r4-r11, lr}}");
    w!(out, "    .cfi_def_cfa_offset 40");
    w!(out, "    .cfi_offset lr, -8");
    w!(out, "    .cfi_offset r11, -12");
    w!(out, "    .cfi_offset r10, -16");
    w!(out, "    .cfi_offset r9, -20");
    w!(out, "    .cfi_offset r8, -24");
    w!(out, "    .cfi_offset r7, -28");
    w!(out, "    .cfi_offset r6, -32");
    w!(out, "    .cfi_offset r5, -36");
    w!(out, "    .cfi_offset r4, -40");
    w!(out, "    sub sp, sp, #4");
    w!(out, "    mov r11, sp");
    w!(out, "    .cfi_def_cfa_register r11");

    // Reserve the spill area below the saved registers when the runtime describes one.
    let spill_area = match (
        runtime.get(KnownLayoutConstant::SpillAreaOffset),
        runtime.get(KnownLayoutConstant::SpillAreaSlots),
    ) {
        (Some(offset), Some(slots)) => (offset + slots * 8 + 7) & !7,
        _ => 0,
    };
    if spill_area != 0 {
        w!(out, "    sub sp, sp, #{spill_area}");
    }

    let interp_ctx = runtime[KnownLayoutConstant::VmRunningExecutionContext];
    let heap_region_base = runtime[KnownLayoutConstant::VmHeapRegionBase];
    w!(out, "    mov r5, r0              // pb = bytecode base");
    w!(out, "    mov r6, r2              // values = values array");
    w!(out, "    mov {VM_REGISTER}, r3    // vm = VM*");
    w!(out, "    ldr r7, [{VM_REGISTER}, #{interp_ctx}]  // exec_ctx");
    w!(out, "    ldr r9, [{VM_REGISTER}, #{heap_region_base}]  // heap region base");

    // The dispatch table comes from the running context's executable.
    let exec_executable = runtime[KnownLayoutConstant::ExecutionContextExecutable];
    let dispatch_table_index = runtime[KnownLayoutConstant::ExecutableDispatchTableIndex];
    let vm_dispatch_tables = runtime[KnownLayoutConstant::VmDispatchTables];
    let dispatch_table_index_mask = runtime[KnownLayoutConstant::DispatchTableIndexMask];
    w!(out, "    ldr r0, [r7, #{exec_executable}]");
    if (0..=4095).contains(&dispatch_table_index) {
        w!(out, "    ldrb r1, [r0, #{dispatch_table_index}]");
    } else {
        emit_add_imm(out, "r1", "r0", i64::from(dispatch_table_index));
        w!(out, "    ldrb r1, [r1]");
    }
    if rotated_imm8(i64::from(dispatch_table_index_mask)) {
        w!(out, "    and r1, r1, #{dispatch_table_index_mask}");
    } else {
        emit_mov_imm(out, "r2", i64::from(dispatch_table_index_mask));
        w!(out, "    and r1, r1, r2");
    }
    emit_add_imm(out, "r0", VM_REGISTER, i64::from(vm_dispatch_tables));
    w!(out, "    ldr r8, [r0, r1, lsl #2]  // dispatch table");

    // d8 keeps the canonical NaN bits, the way AArch64 pins them in d8 too.
    let canon_nan = runtime[KnownLayoutConstant::CanonicalNanBits];
    emit_mov_imm_pair(out, "r0", "r1", canon_nan);
    w!(out, "    vmov d8, r0, r1          // d8 = CANON_NAN_BITS");

    // Dispatch to the first instruction: pc = entry_point, then load its opcode byte.
    w!(out, "    mov r4, r1              // pc = entry_point");
    w!(out, "    ldrb r12, [r5, r4]");
    w!(out, "    ldr r12, [r8, r12, lsl #2]");
    w!(out, "    bx r12");
    w!(out);
}

fn generate_fallback_handler(out: &mut String, program: &Program, _object_format: ObjectFormat) {
    emit_handler_alignment(out, object_format);
    w!(out, "asm_debugger_trampoline:");
    w!(out, "    mov r0, {VM_REGISTER}");
    w!(out, "    mov r1, r4              // pc");
    emit_sync_pc_to_execution_context(out, program);
    w!(out, "    bl CSYM({BREAKPOINT_CHECK})");
    emit_state_reload(out, program);
    // The reload may have picked up a different bytecode base, so recompute the opcode byte
    // from the synced program counter.
    let program_counter = runtime(program)[KnownLayoutConstant::ExecutionContextProgramCounter];
    w!(out, "    ldr r1, [r7, #{program_counter}]");
    w!(out, "    ldrb r12, [r5, r1]");
    w!(out, "    ldr r12, [r8, r12, lsl #2]");
    w!(out, "    bx r12");
    w!(out);

    emit_handler_alignment(out, object_format);
    w!(out, "asm_handler_fallback:");
    w!(out, "    mov r0, {VM_REGISTER}");
    w!(out, "    mov r1, r4              // pc");
    emit_sync_pc_to_execution_context(out, program);
    w!(out, "    add r2, r5, r4          // instruction pointer");
    w!(out, "    bl CSYM({FALLBACK_HANDLER})");
    // A negative return means exit.
    w!(out, "    tst r0, r0");
    w!(out, "    bmi .Lexit");
    emit_state_reload(out, program);
    w!(out, "    mov r4, r0              // new pc");
    emit_dispatch_from_pc(out);
    w!(out, "asm_handler_fallback_hot_end:");
    w!(out, "asm_handler_fallback_cold:");
    w!(out, "asm_handler_fallback_cold_end:");
    w!(out);
}

/// Reload exec_ctx (r7), pb (r5), values (r6) and the dispatch table (r8) from the VM* in r10.
fn emit_state_reload(out: &mut String, program: &Program) {
    let runtime = runtime(program);
    let interp_ctx = runtime[KnownLayoutConstant::VmRunningExecutionContext];
    let exec_executable = runtime[KnownLayoutConstant::ExecutionContextExecutable];
    let exec_bytecode = runtime[KnownLayoutConstant::ExecutableBytecodeData];
    let sizeof_execctx = runtime[KnownLayoutConstant::SizeOfExecutionContext];
    w!(out, "    ldr r7, [{VM_REGISTER}, #{interp_ctx}]");
    w!(out, "    ldr r0, [r7, #{exec_executable}]");
    w!(out, "    ldr r5, [r0, #{exec_bytecode}]");
    emit_add_imm(out, "r6", "r7", i64::from(sizeof_execctx));
    // Re-read the dispatch table the same way the entry point did.
    let dispatch_table_index = runtime[KnownLayoutConstant::ExecutableDispatchTableIndex];
    let vm_dispatch_tables = runtime[KnownLayoutConstant::VmDispatchTables];
    let dispatch_table_index_mask = runtime[KnownLayoutConstant::DispatchTableIndexMask];
    w!(out, "    ldrb r1, [r0, #{dispatch_table_index}]");
    if rotated_imm8(i64::from(dispatch_table_index_mask)) {
        w!(out, "    and r1, r1, #{dispatch_table_index_mask}");
    } else {
        emit_mov_imm(out, "r2", i64::from(dispatch_table_index_mask));
        w!(out, "    and r1, r1, r2");
    }
    emit_add_imm(out, "r0", VM_REGISTER, i64::from(vm_dispatch_tables));
    w!(out, "    ldr r8, [r0, r1, lsl #2]");
}

fn emit_sync_pc_to_execution_context(out: &mut String, program: &Program) {
    let program_counter = runtime(program)[KnownLayoutConstant::ExecutionContextProgramCounter];
    w!(out, "    str r1, [r7, #{program_counter}]");
}

/// Dispatch from the pc in r4, which already points at the next instruction.
fn emit_dispatch_from_pc(out: &mut String) {
    w!(out, "    ldrb r12, [r5, r4]");
    w!(out, "    ldr r12, [r8, r12, lsl #2]");
    w!(out, "    bx r12");
}

/// Emit a 32-bit immediate into one register with movw/movt.
fn emit_mov_imm(out: &mut String, destination: &str, value: i64) {
    let value = value as u64;
    let low = (value & 0xffff) as i64;
    let high = ((value >> 16) & 0xffff) as i64;
    w!(out, "    movw {destination}, #{low}");
    if high != 0 {
        w!(out, "    movt {destination}, #{high}");
    }
}

/// Emit a 64-bit immediate into a register pair, low half first.
fn emit_mov_imm_pair(out: &mut String, low: &str, high: &str, value: i64) {
    let value = value as u64;
    emit_mov_imm(out, low, (value & 0xffff_ffff) as i64);
    emit_mov_imm(out, high, (value >> 32) as i64);
}

/// Emit an add with a materializable immediate.
fn emit_add_imm(out: &mut String, destination: &str, source: &str, immediate: i64) {
    if immediate == 0 {
        if destination != source {
            w!(out, "    mov {destination}, {source}");
        }
    } else if rotated_imm8(immediate) {
        w!(out, "    add {destination}, {source}, #{immediate}");
    } else if rotated_imm8(-immediate) {
        w!(out, "    sub {destination}, {source}, #{}", -immediate);
    } else {
        w!(out, "    push {{r0, r1}}");
        emit_mov_imm(out, "r0", immediate);
        w!(out, "    add {destination}, {source}, r0");
        w!(out, "    pop {{r0, r1}}");
    }
}

fn format_machine_memory_address(address: &MachineMemoryAddress, addressing: MemoryAddressing) -> String {
    match addressing {
        MemoryAddressing::Base => {
            let (None, None, None) = (address.index, address.scale, address.displacement) else {
                unreachable!("finalized ARM base address has extra components")
            };
            format!("[{}]", address.base)
        }
        MemoryAddressing::Immediate => {
            let (None, None, Some(offset)) = (address.index, address.scale, address.displacement) else {
                unreachable!("finalized ARM immediate address has invalid components")
            };
            if offset == 0 {
                format!("[{}]", address.base)
            } else {
                format!("[{}, #{}]", address.base, offset)
            }
        }
        MemoryAddressing::Register => {
            let (Some(index), None, None) = (address.index, address.scale, address.displacement) else {
                unreachable!("finalized ARM register address has invalid components")
            };
            format!("[{}, {}]", address.base, index)
        }
    }
}

fn emit_instruction(out: &mut String, insn: &MachineInstruction, handler: &Handler) {
    let opcode = insn.opcode.arm();
    debug_assert!(!opcode.is_pseudo());
    // Wide moves and the u64 forms print as two instructions, so they bypass the simple
    // printer the table provides for the narrow cases.
    if let Opcode::Load {
        width: MemoryWidth::DoubleWord | MemoryWidth::Double,
        ..
    }
    | Opcode::Store {
        width: MemoryWidth::DoubleWord | MemoryWidth::Double,
        ..
    }
    | Opcode::BitwiseNot(IntegerWidth::U64) = opcode
    {
        emit_wide_instruction(out, insn, opcode, handler);
        return;
    }
    if emit_simple_instruction(out, insn, opcode.simple_instruction(), |operand| match operand {
        Operand::Label(_) => super::emitter::resolve_label(operand, handler),
        Operand::Address(address) => match opcode {
            Opcode::Load { addressing, .. } | Opcode::Store { addressing, .. } => {
                format_machine_memory_address(address, addressing)
            }
            _ => unreachable!("ARM opcode has no resolved operand"),
        },
        _ => unreachable!("resolved ARM operand must be an address or label"),
    }) {
        return;
    }
    match opcode {
        Opcode::Label => emit_label(out, insn, handler),
        Opcode::Negate => {
            // A u64 negate: NOT both halves, then add one through the carry.
            let destination = insn.physical_register(0);
            let high = high_half(destination);
            w!(out, "    mvn {destination}, {destination}");
            w!(out, "    mvn {high}, {high}");
            w!(out, "    adds {destination}, {destination}, #1");
            w!(out, "    adc {high}, {high}, #0");
        }
        Opcode::BitwiseNot(IntegerWidth::U64) => {
            let destination = insn.physical_register(0);
            let high = high_half(destination);
            w!(out, "    mvn {destination}, {destination}");
            w!(out, "    mvn {high}, {high}");
        }
        Opcode::SignExtend32To64 => {
            let [destination, source] = [insn.physical_register(0), insn.physical_register(1)];
            let high = high_half(destination);
            w!(out, "    mov {destination}, {source}");
            w!(out, "    mov {high}, {destination}, asr #31");
        }
        Opcode::MoveFloatBits => {
            let (first, second) = (insn.physical_register(0), insn.physical_register(1));
            match (first.class(), second.class()) {
                (super::registers::RegisterClass::FloatingPoint, super::registers::RegisterClass::GeneralPurpose) => {
                    let high = high_half(second);
                    w!(out, "    vmov {first}, {second}, {high}");
                }
                (super::registers::RegisterClass::GeneralPurpose, super::registers::RegisterClass::FloatingPoint) => {
                    let high = high_half(first);
                    w!(out, "    vmov {first}, {high}, {second}");
                }
                (super::registers::RegisterClass::FloatingPoint, super::registers::RegisterClass::FloatingPoint) => {
                    w!(out, "    vmov {first}, {second}");
                }
                (super::registers::RegisterClass::GeneralPurpose, super::registers::RegisterClass::GeneralPurpose) => {
                    let (first_high, second_high) = (high_half(first), high_half(second));
                    w!(out, "    mov {first}, {second}");
                    w!(out, "    mov {first_high}, {second_high}");
                }
            }
        }
        Opcode::DecompressCellPointer => {
            let [destination, source] = [insn.physical_register(0), insn.physical_register(1)];
            w!(out, "    add {destination}, r9, {source}");
        }
        Opcode::SelectNotEqualElseZero => {
            let [destination, source] = [insn.physical_register(0), insn.physical_register(1)];
            w!(out, "    cmp {source}, #0");
            w!(out, "    movne {destination}, {source}");
            w!(out, "    moveq {destination}, #0");
        }
        _ => unreachable!("target pseudo reached the ARM machine printer"),
    }
}

/// The instructions whose u64 forms print as a pair of 32-bit instructions.
fn emit_wide_instruction(out: &mut String, insn: &MachineInstruction, opcode: Opcode, _handler: &Handler) {
    match opcode {
        Opcode::Load { .. } => {
            let destination = insn.physical_register(0);
            let high = high_half(destination);
            let Operand::Address(address) = &insn.operands[1] else {
                unreachable!("arm load address was verified");
            };
            let base = address.base;
            let offset = address.displacement.unwrap_or(0);
            if offset == 0 {
                w!(out, "    ldr {destination}, [{base}]");
                w!(out, "    ldr {high}, [{base}, #4]");
            } else {
                w!(out, "    ldr {destination}, [{base}, #{offset}]");
                w!(out, "    ldr {high}, [{base}, #{}]", offset + 4);
            }
        }
        Opcode::Store { .. } => {
            let source = insn.physical_register(1);
            let high = high_half(source);
            let Operand::Address(address) = &insn.operands[0] else {
                unreachable!("arm store address was verified");
            };
            let base = address.base;
            let offset = address.displacement.unwrap_or(0);
            if offset == 0 {
                w!(out, "    str {source}, [{base}]");
                w!(out, "    str {high}, [{base}, #4]");
            } else {
                w!(out, "    str {source}, [{base}, #{offset}]");
                w!(out, "    str {high}, [{base}, #{}]", offset + 4);
            }
        }
        Opcode::BitwiseNot(_) => {
            let destination = insn.physical_register(0);
            let high = high_half(destination);
            w!(out, "    mvn {destination}, {destination}");
            w!(out, "    mvn {high}, {high}");
        }
        _ => unreachable!("not a wide ARM instruction"),
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn pairs_each_allocatable_register_with_its_partner() {
        assert_eq!(high_half(registers::R0), registers::R1);
        assert_eq!(high_half(registers::R2), registers::R3);
        assert_eq!(high_half(registers::R12), registers::LR);
    }

    #[test]
    fn recognizes_rotated_immediates() {
        assert!(rotated_imm8(0));
        assert!(rotated_imm8(255));
        assert!(rotated_imm8(0xff00_0000u32 as i64));
        assert!(!rotated_imm8(0x100));
    }
}
