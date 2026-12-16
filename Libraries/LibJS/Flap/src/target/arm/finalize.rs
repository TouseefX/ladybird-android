/*
 * Copyright (c) 2026-present, the Ladybird developers.
 *
 * SPDX-License-Identifier: BSD-2-Clause
 */

//! The ARMv7 backend's implementation of the shared backend interface.
//!
//! Every operation family is added here as its ARM encoding lands in the arm module;
//! until then the method panics with "not implemented", so nothing wrong is emitted.

use crate::target::backend::{ArmBackend, Backend};
use crate::target::description::ArchitectureOpcode;
use crate::target::description::{
    BinaryOperation, FloatCondition, FloatingPointOperation, IntegerWidth, MemoryWidth, Operation, OverflowOperation,
    PairWidth, ShiftOperation, SignCondition, ZeroCondition,
};
use crate::target::finalize_support::Emit;
use crate::target::ir::AllocatedOperand;
use crate::target::registers::PhysicalRegister;
use crate::CompileError;
use crate::low_ir::Label;

#[allow(unused_variables)]
impl Backend for ArmBackend {
        fn branch_float(
            &self,
            emit: &mut Emit<'_>,
            lhs: PhysicalRegister,
            rhs: PhysicalRegister,
            emit_compare: bool,
            condition: FloatCondition,
            target: &Label,
        )
    {
        unimplemented!("the ARMv7 encoding of this operation is not implemented yet")
    }

        fn branch_zero(
            &self,
            emit: &mut Emit<'_>,
            value: PhysicalRegister,
            width: IntegerWidth,
            condition: ZeroCondition,
            target: &Label,
        )
    {
        unimplemented!("the ARMv7 encoding of this operation is not implemented yet")
    }

        fn branch_sign(
            &self,
            emit: &mut Emit<'_>,
            value: PhysicalRegister,
            width: IntegerWidth,
            condition: SignCondition,
            target: &Label,
        )
    {
        unimplemented!("the ARMv7 encoding of this operation is not implemented yet")
    }

        fn box_int32(
            &self,
            emit: &mut Emit<'_>,
            destination: PhysicalRegister,
            source: PhysicalRegister,
            clean: bool,
        ) -> Result<(), CompileError>
    {
        unimplemented!("the ARMv7 encoding of this operation is not implemented yet")
    }

        fn update_bit(&self, emit: &mut Emit<'_>, destination: PhysicalRegister, bit: u32, operation: Operation)
    {
        unimplemented!("the ARMv7 encoding of this operation is not implemented yet")
    }

        fn extract_tag(&self, emit: &mut Emit<'_>, destination: PhysicalRegister, source: PhysicalRegister)
    {
        unimplemented!("the ARMv7 encoding of this operation is not implemented yet")
    }

        fn unbox_object(
            &self,
            emit: &mut Emit<'_>,
            destination: PhysicalRegister,
            source: PhysicalRegister,
        ) -> Result<(), CompileError>
    {
        unimplemented!("the ARMv7 encoding of this operation is not implemented yet")
    }

        fn decompress_cell_pointer(
            &self,
            emit: &mut Emit<'_>,
            destination: PhysicalRegister,
            source: PhysicalRegister,
            nullable: bool,
        )
    {
        unimplemented!("the ARMv7 encoding of this operation is not implemented yet")
    }

        fn float_operation(
            &self,
            emit: &mut Emit<'_>,
            opcode: ArchitectureOpcode,
            _operation: FloatingPointOperation,
            operands: &[AllocatedOperand],
        )
    {
        unimplemented!("the ARMv7 encoding of this operation is not implemented yet")
    }

        fn checked_float_conversion(
            &self,
            emit: &mut Emit<'_>,
            operation: FloatingPointOperation,
            destination: PhysicalRegister,
            source: PhysicalRegister,
            scratches: &[AllocatedOperand],
            failure: &Label,
        )
    {
        unimplemented!("the ARMv7 encoding of this operation is not implemented yet")
    }

        fn helper_call(&self, emit: &mut Emit<'_>, function: crate::low_ir::Relocation, argument_count: usize)
    {
        unimplemented!("the ARMv7 encoding of this operation is not implemented yet")
    }

        fn interpreter_call(&self, emit: &mut Emit<'_>, function: crate::low_ir::Relocation) -> Result<(), CompileError>
    {
        unimplemented!("the ARMv7 encoding of this operation is not implemented yet")
    }

        fn raw_native_call(&self, emit: &mut Emit<'_>, operands: &[AllocatedOperand])
    {
        unimplemented!("the ARMv7 encoding of this operation is not implemented yet")
    }

        fn slow_path_call(&self, emit: &mut Emit<'_>, operands: &[AllocatedOperand]) -> Result<(), CompileError>
    {
        unimplemented!("the ARMv7 encoding of this operation is not implemented yet")
    }

        fn binary_slow_path_call(&self, emit: &mut Emit<'_>, operands: &[AllocatedOperand]) -> Result<(), CompileError>
    {
        unimplemented!("the ARMv7 encoding of this operation is not implemented yet")
    }

        fn jump_slow_path_call(&self, emit: &mut Emit<'_>, operands: &[AllocatedOperand]) -> Result<(), CompileError>
    {
        unimplemented!("the ARMv7 encoding of this operation is not implemented yet")
    }

        fn dispatch_current(&self, emit: &mut Emit<'_>, scratches: &[AllocatedOperand]) -> Result<(), CompileError>
    {
        unimplemented!("the ARMv7 encoding of this operation is not implemented yet")
    }

        fn dispatch_variable(
            &self,
            emit: &mut Emit<'_>,
            size: PhysicalRegister,
            scratches: &[AllocatedOperand],
        ) -> Result<(), CompileError>
    {
        unimplemented!("the ARMv7 encoding of this operation is not implemented yet")
    }

        fn dispatch_next(&self, emit: &mut Emit<'_>, size: u32, scratches: &[AllocatedOperand])
        -> Result<(), CompileError>
    {
        unimplemented!("the ARMv7 encoding of this operation is not implemented yet")
    }

        fn finalize_nonzero_assertion(
            &self,
            emit: &mut Emit<'_>,
            operands: &[AllocatedOperand],
            failure_label: Option<Label>,
        ) -> Result<(), CompileError>
    {
        unimplemented!("the ARMv7 encoding of this operation is not implemented yet")
    }

        fn finalize_scalar_compare_branch(
            &self,
            emit: &mut Emit<'_>,
            operation: Operation,
            operands: &[AllocatedOperand],
        ) -> Result<(), CompileError>
    {
        unimplemented!("the ARMv7 encoding of this operation is not implemented yet")
    }

        fn finalize_bit_branch(
            &self,
            emit: &mut Emit<'_>,
            operation: Operation,
            operands: &[AllocatedOperand],
        ) -> Result<(), CompileError>
    {
        unimplemented!("the ARMv7 encoding of this operation is not implemented yet")
    }

        fn finalize_value_representation_branch(
            &self,
            emit: &mut Emit<'_>,
            operation: Operation,
            operands: &[AllocatedOperand],
        )
    {
        unimplemented!("the ARMv7 encoding of this operation is not implemented yet")
    }

        fn branch_memory(
            &self,
            emit: &mut Emit<'_>,
            operation: Operation,
            operands: &[AllocatedOperand],
        ) -> Result<(), CompileError>
    {
        unimplemented!("the ARMv7 encoding of this operation is not implemented yet")
    }

        fn finalize_any_equal_branch(&self, emit: &mut Emit<'_>, operands: &[AllocatedOperand])
        -> Result<(), CompileError>
    {
        unimplemented!("the ARMv7 encoding of this operation is not implemented yet")
    }

        fn finalize_canonicalize_nan(&self, emit: &mut Emit<'_>, operands: &[AllocatedOperand])
        -> Result<(), CompileError>
    {
        unimplemented!("the ARMv7 encoding of this operation is not implemented yet")
    }

        fn move_instruction(
            &self,
            emit: &mut Emit<'_>,
            opcode: ArchitectureOpcode,
            width: IntegerWidth,
            operands: &[AllocatedOperand],
        ) -> Result<(), CompileError>
    {
        unimplemented!("the ARMv7 encoding of this operation is not implemented yet")
    }

        fn finalize_effective_address(
            &self,
            emit: &mut Emit<'_>,
            opcode: ArchitectureOpcode,
            operands: &[AllocatedOperand],
        ) -> Result<(), CompileError>
    {
        unimplemented!("the ARMv7 encoding of this operation is not implemented yet")
    }

        fn finalize_vm_load(&self, emit: &mut Emit<'_>, operands: &[AllocatedOperand])
    {
        unimplemented!("the ARMv7 encoding of this operation is not implemented yet")
    }

        fn finalize_program_counter_load(&self, emit: &mut Emit<'_>, operands: &[AllocatedOperand])
    {
        unimplemented!("the ARMv7 encoding of this operation is not implemented yet")
    }

        fn finalize_operand_store(&self, emit: &mut Emit<'_>, operands: &[AllocatedOperand]) -> Result<(), CompileError>
    {
        unimplemented!("the ARMv7 encoding of this operation is not implemented yet")
    }

        fn finalize_label_load(&self, emit: &mut Emit<'_>, operands: &[AllocatedOperand]) -> Result<(), CompileError>
    {
        unimplemented!("the ARMv7 encoding of this operation is not implemented yet")
    }

        fn goto_handler(&self, emit: &mut Emit<'_>, operands: &[AllocatedOperand]) -> Result<(), CompileError>
    {
        unimplemented!("the ARMv7 encoding of this operation is not implemented yet")
    }

        fn dispatch_secondary(&self, emit: &mut Emit<'_>, operands: &[AllocatedOperand]) -> Result<(), CompileError>
    {
        unimplemented!("the ARMv7 encoding of this operation is not implemented yet")
    }

        fn goto_bytecode_target(&self, emit: &mut Emit<'_>, operands: &[AllocatedOperand]) -> Result<(), CompileError>
    {
        unimplemented!("the ARMv7 encoding of this operation is not implemented yet")
    }

        fn finalize_execution_context_store(
            &self,
            emit: &mut Emit<'_>,
            operands: &[AllocatedOperand],
        ) -> Result<(), CompileError>
    {
        unimplemented!("the ARMv7 encoding of this operation is not implemented yet")
    }

        fn finalize_indexed_offset_store(&self, emit: &mut Emit<'_>, operands: &[AllocatedOperand])
    {
        unimplemented!("the ARMv7 encoding of this operation is not implemented yet")
    }

        fn finalize_memory_increment(&self, emit: &mut Emit<'_>, operands: &[AllocatedOperand])
        -> Result<(), CompileError>
    {
        unimplemented!("the ARMv7 encoding of this operation is not implemented yet")
    }

        fn finalize_memory_update(
            &self,
            emit: &mut Emit<'_>,
            operation: BinaryOperation,
            width: MemoryWidth,
            operands: &[AllocatedOperand],
        ) -> Result<(), CompileError>
    {
        unimplemented!("the ARMv7 encoding of this operation is not implemented yet")
    }

        fn finalize_scalar_load(
            &self,
            emit: &mut Emit<'_>,
            opcode: ArchitectureOpcode,
            width: MemoryWidth,
            signed: bool,
            operands: &[AllocatedOperand],
        ) -> Result<(), CompileError>
    {
        unimplemented!("the ARMv7 encoding of this operation is not implemented yet")
    }

        fn finalize_scalar_store(
            &self,
            emit: &mut Emit<'_>,
            opcode: ArchitectureOpcode,
            width: MemoryWidth,
            operands: &[AllocatedOperand],
        ) -> Result<(), CompileError>
    {
        unimplemented!("the ARMv7 encoding of this operation is not implemented yet")
    }

        fn finalize_pair_load(
            &self,
            emit: &mut Emit<'_>,
            width: PairWidth,
            operands: &[AllocatedOperand],
        ) -> Result<(), CompileError>
    {
        unimplemented!("the ARMv7 encoding of this operation is not implemented yet")
    }

        fn finalize_pair_store(
            &self,
            emit: &mut Emit<'_>,
            width: PairWidth,
            indexed: bool,
            operands: &[AllocatedOperand],
        ) -> Result<(), CompileError>
    {
        unimplemented!("the ARMv7 encoding of this operation is not implemented yet")
    }

        fn finalize_or32_branch(
            &self,
            emit: &mut Emit<'_>,
            condition: SignCondition,
            operands: &[AllocatedOperand],
        ) -> Result<(), CompileError>
    {
        unimplemented!("the ARMv7 encoding of this operation is not implemented yet")
    }

        fn add_subtract(
            &self,
            emit: &mut Emit<'_>,
            opcode: ArchitectureOpcode,
            operands: &[AllocatedOperand],
        ) -> Result<(), CompileError>
    {
        unimplemented!("the ARMv7 encoding of this operation is not implemented yet")
    }

        fn finalize_binary_operation(
            &self,
            emit: &mut Emit<'_>,
            operation: BinaryOperation,
            width: IntegerWidth,
            operands: &[AllocatedOperand],
        ) -> Result<(), CompileError>
    {
        unimplemented!("the ARMv7 encoding of this operation is not implemented yet")
    }

        fn finalize_overflow_operation(
            &self,
            emit: &mut Emit<'_>,
            operation: OverflowOperation,
            operands: &[AllocatedOperand],
        )
    {
        unimplemented!("the ARMv7 encoding of this operation is not implemented yet")
    }

        fn finalize_shift(
            &self,
            emit: &mut Emit<'_>,
            operation: ShiftOperation,
            width: IntegerWidth,
            operands: &[AllocatedOperand],
        )
    {
        unimplemented!("the ARMv7 encoding of this operation is not implemented yet")
    }

        fn finalize_divide(&self, emit: &mut Emit<'_>, width: IntegerWidth, operands: &[AllocatedOperand])
    {
        unimplemented!("the ARMv7 encoding of this operation is not implemented yet")
    }

        fn branch_ordered_float(
            &self,
            emit: &mut Emit<'_>,
            lhs: PhysicalRegister,
            rhs: PhysicalRegister,
            comparison: crate::intrinsic::OrderedFloatComparison,
            target: &Label,
        ) -> Result<(), CompileError>
    {
        unimplemented!("the ARMv7 encoding of this operation is not implemented yet")
    }

        fn finalize_numeric(
            &self,
            emit: &mut Emit<'_>,
            operation: crate::intrinsic::NumericOperation,
            operands: &[AllocatedOperand],
        ) -> Result<(), CompileError>
    {
        unimplemented!("the ARMv7 encoding of this operation is not implemented yet")
    }

        fn finalize_vector(
            &self,
            emit: &mut Emit<'_>,
            operation: crate::intrinsic::VectorOperation,
            operands: &[AllocatedOperand],
        ) -> Result<(), CompileError>
    {
        unimplemented!("the ARMv7 encoding of this operation is not implemented yet")
    }

        fn finalize_atomic(
            &self,
            emit: &mut Emit<'_>,
            operation: crate::intrinsic::AtomicOperation,
            operands: &[AllocatedOperand],
        ) -> Result<(), CompileError>
    {
        unimplemented!("the ARMv7 encoding of this operation is not implemented yet")
    }
}
