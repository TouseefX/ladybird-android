// The build script lays types out the way the build machine does, since it computes the layout module's
// constants on the host. For a 32-bit target the generators read the recorded 32-bit values instead, so
// the constants and assertion strings they emit match the target the library is compiled for.
include!("layout_arm32_record.rs");

use std::sync::OnceLock;

fn is_32_bit_target() -> bool {
    static CACHED: OnceLock<bool> = OnceLock::new();
    *CACHED.get_or_init(|| {
        let target = std::env::var("TARGET").unwrap_or_default();
        let looks_32 = target.contains("armv7")
            || target.contains("i686")
            || target.contains("thumb")
            || target.contains("eabi");
        looks_32 && !target.contains("64")
    })
}

/// Whether the layout values the host computes are the ones the target needs.
pub fn is_host_target() -> bool {
    !is_32_bit_target()
}

fn base_name(type_name: &str) -> &str {
    type_name.rsplit("::").next().unwrap_or(type_name).split('<').next().unwrap_or(type_name)
}

pub fn offset(type_name: &str, field: &str, host: usize) -> usize {
    if is_32_bit_target() {
        let ty = base_name(type_name);
        if let Some((_, _, value)) = ARM32_OFFSETS.iter().find(|(t, f, _)| *t == ty && *f == field) {
            return *value;
        }
    }
    host
}

pub fn size(type_name: &str, host: usize) -> usize {
    if is_32_bit_target() {
        let ty = base_name(type_name);
        if let Some((_, value)) = ARM32_SIZES.iter().find(|(t, _)| *t == ty) {
            return *value;
        }
    }
    host
}

pub fn align(type_name: &str, host: usize) -> usize {
    if is_32_bit_target() {
        let ty = base_name(type_name);
        if let Some((_, value)) = ARM32_ALIGNS.iter().find(|(t, _)| *t == ty) {
            return *value;
        }
    }
    host
}

pub fn field_size(type_name: &str, field: &str, host: usize) -> usize {
    if is_32_bit_target() {
        let ty = base_name(type_name);
        if let Some((_, _, value)) = ARM32_FIELD_SIZES.iter().find(|(t, f, _)| *t == ty && *f == field) {
            return *value;
        }
    }
    host
}

pub fn constant(name: &str, host: usize) -> usize {
    if is_32_bit_target() {
        if let Some((_, value)) = ARM32_CONSTANTS.iter().find(|(n, _)| *n == name) {
            return *value;
        }
    }
    host
}
