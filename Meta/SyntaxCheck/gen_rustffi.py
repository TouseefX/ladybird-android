#!/usr/bin/env python3
"""Generates Build/syntax32/RustFFI.h, a stand-in for the header cbindgen makes during LibGC's Rust build.

The real header can only be made where cargo runs, so the local syntax checks use this instead. It pattern-matches
the same things cbindgen does — pub constants, type aliases, enums, structs and extern "C" functions — which is all
the C++ sees. Types it doesn't understand become void*, which parses; anything the C++ actually operates on is named
in the Rust sources and maps exactly.
"""

import pathlib
import re
import sys

SRC = pathlib.Path("Libraries/LibGC/Rust/src")
OUT = pathlib.Path(sys.argv[1] if len(sys.argv) > 1 else "Build/syntax32/RustFFI.h")

PRIMITIVES = {
    "u8": "uint8_t", "u16": "uint16_t", "u32": "uint32_t", "u64": "uint64_t",
    "i8": "int8_t", "i16": "int16_t", "i32": "int32_t", "i64": "int64_t",
    "usize": "size_t", "isize": "ptrdiff_t", "bool": "bool",
    "f32": "float", "f64": "double",
    "c_void": "void", "c_char": "char", "c_int": "int", "c_uint": "unsigned",
    "uintptr_t": "uintptr_t", "intptr_t": "intptr_t",
}


def strip_generics(text):
    """Drops <...> groups, tracking nesting, so Foo<u32> becomes Foo."""
    out = []
    depth = 0
    for char in text:
        if char == "<":
            depth += 1
        elif char == ">":
            depth = max(0, depth - 1)
        elif depth == 0:
            out.append(char)
    return "".join(out)


def map_type(rust, structs=frozenset(), aliases=frozenset()):
    """Maps a Rust type to the C++ type it becomes in the header."""
    text = " ".join(rust.split())
    if not text or text == "_":
        return "void*"
    # References cross the FFI as pointers; lifetimes drop, and &mut stays non-const.
    if text.startswith("&"):
        rest = re.sub(r"^&\s*(?:'\w+\s*)?", "", text)
        mutable = bool(re.match(r"mut\s+", rest))
        inner = map_type(re.sub(r"^mut\s+", "", rest), structs, aliases)
        if inner.endswith("*"):
            return inner[:-1].rstrip() + (" *" if mutable else " const *")
        return f"{inner}*" if mutable else f"const {inner}*"
    # UnsafeCell<T> and Cell<T> are transparent: the C++ sees the T.
    for wrapper in ("UnsafeCell", "Cell"):
        wrapped = re.fullmatch(wrapper + r"<(.+)>", text)
        if wrapped:
            return map_type(wrapped.group(1), structs, aliases)
    # Option<...> of a pointer is just the pointer.
    option = re.fullmatch(r"Option<(.+)>", text)
    if option:
        inner = option.group(1)
        if inner.startswith(("*", "&", "NonNull<")):
            return map_type(inner, structs, aliases)
        return "void*"
    nonnull = re.fullmatch(r"NonNull<(.+)>", text)
    if nonnull:
        return map_type("*mut " + nonnull.group(1), structs, aliases)
    pointer = re.fullmatch(r"\*(mut|const)\s+(.+)", text)
    if pointer:
        is_const = pointer.group(1) == "const"
        inner = map_type(pointer.group(2), structs, aliases)
        if inner.endswith("*"):
            return inner[:-1].rstrip() + (" const *" if is_const else " *")
        return f"const {inner}*" if is_const else f"{inner}*"
    # Paths to the primitives, such as core::ffi::c_void, are the primitives.
    unqualified = text.split("::")[-1]
    if unqualified in PRIMITIVES and "::" in text:
        return PRIMITIVES[unqualified]
    if text in PRIMITIVES:
        return PRIMITIVES[text]
    if text in aliases or text in structs:
        return text
    # Tuples and unknowns are opaque; a bare void field or parameter doesn't parse, so they become pointers.
    if text.startswith("("):
        return "void*"
    plain = strip_generics(text)
    if plain in aliases or plain in structs:
        return plain
    return "void*"


def take_group(text, start, open_char, close_char):
    """Returns the text between the bracket at start and its match, and the index after it."""
    depth = 0
    for index in range(start, len(text)):
        if text[index] == open_char:
            depth += 1
        elif text[index] == close_char:
            depth -= 1
            if depth == 0:
                return text[start + 1:index], index + 1
    raise ValueError(f"unbalanced {open_char} in {text[:60]!r}")


def take_statement(text, start, terminator):
    """Returns the text up to the terminator outside brackets, and the index after it."""
    depth = 0
    end = start
    while end < len(text):
        char = text[end]
        if char in "([{":
            depth += 1
        elif char in ")]}":
            depth -= 1
        elif char == terminator and depth == 0:
            break
        end += 1
    return text[start:end], end + 1


def split_top_level(text, separator=","):
    """Splits on a separator that isn't inside brackets."""
    parts = []
    depth = 0
    current = []
    for char in text:
        if char in "(<[":
            depth += 1
        elif char in ">)]":
            depth -= 1
        if char == separator and depth == 0:
            parts.append("".join(current))
            current = []
        else:
            current.append(char)
    if current:
        parts.append("".join(current))
    return [part.strip() for part in parts if part.strip()]


def preceding_cfg(text, position):
    """The target_pointer_width cfg an item is gated on, right before position, if any."""
    prefix = text[:position]
    attrs = re.findall(r"#\[cfg\(([^]]*)\)\]\s*$", prefix)
    if not attrs:
        return None
    cfg = attrs[-1].replace(" ", "")
    if cfg == 'target_pointer_width="64"':
        return "w64"
    if cfg == 'not(target_pointer_width="64")':
        return "w32"
    return None


def parse_file(path):
    text = path.read_text()
    # Comments can hold commas and brackets, which would corrupt the item parsing below. No string in these sources
    # holds a "//", so every comment can go at once.
    text = re.sub(r"//[^\n]*", "", text)
    # Test code never reaches the C++.
    text = re.sub(r"#\[cfg\(test\)\]\s*mod\s+\w+\s*\{", "", text)
    consts, aliases, enums, structs, functions = [], [], [], [], []

    for match in re.finditer(r"pub\s+const\s+(\w+)\s*:\s*([^=]+?)\s*=\s*", text):
        value, _ = take_statement(text, match.end(), ";")
        consts.append((match.group(1), match.group(2).strip(), value.strip(), preceding_cfg(text, match.start())))

    for match in re.finditer(r"pub\s+type\s+(\w+)\s*=\s*", text):
        value, _ = take_statement(text, match.end(), ";")
        aliases.append((match.group(1), value.strip()))

    for match in re.finditer(r"#\[repr\(([^)]+)\)\](?:\s*#\[[^\]]*\])*\s*pub\s+enum\s+(\w+)\s*\{", text):
        body, _ = take_group(text, match.end() - 1, "{", "}")
        repr_type = match.group(1).strip().split(",")[0]
        underlying = {"u8": "uint8_t", "u16": "uint16_t", "u32": "uint32_t", "u64": "uint64_t",
                      "usize": "size_t", "isize": "ptrdiff_t"}.get(repr_type, "uint8_t")
        variants = []
        for line in split_top_level(body, ","):
            if not line:
                continue
            name = line.split("=")[0].strip().split("(")[0].strip()
            variants.append(f"    {name},")
        enums.append((match.group(2), underlying, variants))

    for match in re.finditer(r"(?:#\[[^\]]*\]\s*)*pub\s+(?:struct|union)\s+(\w+)(?:<[^>]*>)?\s*([{(])", text):
        name = match.group(1)
        opener = match.group(2)
        body, _ = take_group(text, match.end() - 1, opener, "}" if opener == "{" else ")")
        if opener == "(":
            # A tuple struct: one field per element, named _0, _1, ...
            fields = [("_" + str(index), element.strip(), None)
                      for index, element in enumerate(split_top_level(body))]
            structs.append((name, fields))
            continue
        fields = []
        pending_cfg = None
        for line in split_top_level(body, ","):
            # A field's cfg attribute rides in the same comma-separated part as the field itself.
            cfg_first = re.match(r"#\[cfg\(([^]]*)\)\]\s*(.*)", line, re.S)
            if cfg_first:
                cfg = cfg_first.group(1).replace(" ", "")
                if cfg == 'target_pointer_width="64"':
                    pending_cfg = "w64"
                elif cfg == 'not(target_pointer_width="64")':
                    pending_cfg = "w32"
                line = cfg_first.group(2).strip()
                if not line:
                    continue
            field = re.match(r"(?:pub\s+)?(\w+)\s*:\s*(.+)", line, re.S)
            if not field:
                continue
            fields.append((field.group(1), field.group(2).strip(), pending_cfg))
            pending_cfg = None
        structs.append((name, fields))

    for match in re.finditer(r"pub\s+(?:unsafe\s+)?extern\s+\"C\"\s+fn\s+(\w+)\s*(?:<[^>]*>)?\s*\(", text):
        name = match.group(1)
        args_text, after = take_group(text, match.end() - 1, "(", ")")
        return_text = ""
        return_match = re.match(r"\s*->\s*([^{\n]+?)\s*(?:where[^{\n]*?)?\{", text[after:after + 200], re.S)
        if return_match:
            return_text = return_match.group(1).strip()
        args = []
        for arg in split_top_level(args_text):
            if arg == "...":
                args.append(("...", ""))
                continue
            arg = re.sub(r"^'\w+\s+", "", arg)
            if ":" in arg:
                arg_name, arg_type = arg.split(":", 1)
                arg_name = arg_name.strip().lstrip("_") or "_"
                args.append((arg_name, arg_type.strip()))
            else:
                args.append(("", arg))
        functions.append((name, return_text, args))

    return consts, aliases, enums, structs, functions


def main():
    all_consts, all_aliases, all_enums, all_structs, all_functions = [], [], [], [], []
    for path in sorted(SRC.rglob("*.rs")):
        consts, aliases, enums, structs, functions = parse_file(path)
        all_consts += consts
        all_aliases += aliases
        all_enums += enums
        all_structs += structs
        all_functions += functions

    struct_names = {name for name, _ in all_structs}
    enum_names = {name for name, _, _ in all_enums}
    alias_names = {name for name, _ in all_aliases}

    def mapped(rust):
        # Enums are complete types too, so a field or parameter of one keeps its name.
        return map_type(rust, struct_names | enum_names, alias_names)

    # A struct embedded by value in another must be defined first, so order them by a depth-first walk over the
    # structs each one names.
    order = []
    visiting = set()
    done = set()
    fields_by_name = dict(all_structs)

    def visit(name):
        if name in done or name in visiting:
            return
        visiting.add(name)
        for _, field_type, _cfg in fields_by_name.get(name, []):
            for other in sorted(struct_names, key=len, reverse=True):
                if other != name and re.search(rf"\b{re.escape(other)}\b", field_type):
                    visit(other)
        visiting.discard(name)
        done.add(name)
        order.append(name)

    for name, _ in all_structs:
        visit(name)

    def guarded(items):
        """Renders (cfg, line) pairs, wrapping the target-width-gated ones in #if for the word size at hand."""
        out = []
        state = None
        for cfg, line in items:
            if cfg != state:
                if state is not None:
                    out.append("#endif")
                if cfg == "w64":
                    out.append("#if __SIZEOF_POINTER__ == 8")
                elif cfg == "w32":
                    out.append("#if __SIZEOF_POINTER__ != 8")
                state = cfg
            out.append(line)
        if state is not None:
            out.append("#endif")
        return out

    def field_lines(fields):
        rendered = []
        for field_name, field_type, cfg in fields:
            # An array field keeps its length: uint64_t marked[11];
            array = re.fullmatch(r"\[\s*(.+?)\s*;\s*(.+?)\s*\]", field_type)
            if array:
                rendered.append((cfg, f"    {mapped(array.group(1))} {field_name}[{array.group(2)}];"))
            else:
                rendered.append((cfg, f"    {mapped(field_type)} {field_name};"))
        return guarded(rendered)

    lines = [
        "/* Generated by Meta/SyntaxCheck/gen_rustffi.py for the local syntax checks; the real header comes from",
        " * cbindgen during LibGC's Rust build. */",
        "#pragma once",
        "#include <stdint.h>",
        "#include <stddef.h>",
        "",
        "namespace GC {",
        "namespace FFI {",
        "",
    ]
    lines += guarded([(cfg, f"static constexpr {mapped(rust_type)} {name} = {value};")
                      for name, rust_type, value, cfg in all_consts])
    lines.append("")
    # Forward declarations first: aliases name structs, and struct fields name aliases.
    for name in order:
        lines.append(f"struct {name};")
    lines.append("")
    for name, rust_type in all_aliases:
        if re.fullmatch(r"unsafe\s+extern\s+\"C\"\s+fn\s*\(.*\).*", rust_type, re.S):
            args_text = re.search(r"\((.*)\)", rust_type, re.S).group(1)
            return_type = re.split(r"\)\s*->\s*", rust_type, maxsplit=1)
            args = [mapped(arg.split(":")[-1]) for arg in split_top_level(args_text)] if args_text.strip() else []
            result = mapped(return_type[1]) if len(return_type) > 1 else "void"
            lines.append(f"using {name} = {result} (*)({', '.join(args)});")
        else:
            array = re.fullmatch(r"\[\s*(.+?)\s*;\s*(.+?)\s*\]", rust_type)
            if array:
                lines.append(f"using {name} = {mapped(array.group(1))}[{array.group(2)}];")
            else:
                lines.append(f"using {name} = {mapped(rust_type)};")
    lines.append("")
    for name, underlying, variants in all_enums:
        lines.append(f"enum class {name} : {underlying} {{")
        lines += variants
        lines.append("};")
    lines.append("")
    for name in order:
        lines.append(f"struct {name} {{")
        lines += field_lines(fields_by_name[name]) or ["    char _empty;"]
        lines.append("};")
    lines.append("")
    for name, return_text, args in all_functions:
        rendered = []
        for arg_name, arg_type in args:
            if arg_name == "...":
                rendered.append("...")
                continue
            mapped_type = mapped(arg_type)
            rendered.append(f"{mapped_type} {arg_name}" if arg_name else mapped_type)
        result = mapped(return_text) if return_text else "void"
        lines.append(f"{result} {name}({', '.join(rendered)});")
    lines += ["", "} // namespace FFI", "} // namespace GC", ""]

    OUT.parent.mkdir(parents=True, exist_ok=True)
    OUT.write_text("\n".join(lines))
    print(f"wrote {OUT} ({len(all_consts)} constants, {len(all_aliases)} aliases, {len(all_enums)} enums, "
          f"{len(all_structs)} structs, {len(all_functions)} functions)")


if __name__ == "__main__":
    main()
