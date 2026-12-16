/*
 * Copyright (c) 2022, Leon Albrecht <leon2002.la@gmail.com>
 *
 * SPDX-License-Identifier: BSD-2-Clause
 */

#pragma once

#include <AK/Assertions.h>
#include <AK/BuiltinWrappers.h>
#include <AK/Concepts.h>
#include <AK/Platform.h>
#include <AK/Types.h>

namespace AK {

template<Integral T>
constexpr T exp2(T exponent)
{
    return static_cast<T>(1) << exponent;
}

template<Integral T>
constexpr T log2(T x)
{
    return x ? (8 * sizeof(T) - 1) - count_leading_zeroes(static_cast<MakeUnsigned<T>>(x)) : 0;
}

template<Integral T>
constexpr T ceil_log2(T x)
{
    if (x <= 1)
        return 0;

    return AK::log2(x - 1) + 1;
}

template<Integral I>
constexpr I pow(I base, I exponent)
{
    // https://en.wikipedia.org/wiki/Exponentiation_by_squaring
    if (exponent < 0)
        return 0;
    if (exponent == 0)
        return 1;

    I res = 1;
    while (exponent > 0) {
        if (exponent & 1)
            res *= base;
        base *= base;
        exponent /= 2u;
    }
    return res;
}

template<auto base, Unsigned U = decltype(base)>
constexpr bool is_power_of(U x)
{
    if constexpr (base == 1)
        return x == 1;
    else if constexpr (base == 2)
        return is_power_of_two(x);

    if (base == 0 && x == 0)
        return true;
    if (base == 0 || x == 0)
        return false;

    while (x != 1) {
        if (x % base != 0)
            return false;
        x /= base;
    }
    return true;
}

template<Unsigned T>
constexpr T reinterpret_as_octal(T decimal)
{
    T result = 0;
    T n = 0;
    while (decimal > 0) {
        result += pow<T>(8, n++) * (decimal % 10);
        decimal /= 10;
    }
    return result;
}

template<Unsigned T>
constexpr T gcd(T x, T y)
{
    if (x == 0)
        return y;
    if (y == 0)
        return x;

    int shift = 0;
    while (((x | y) & 1) == 0) {
        x >>= 1;
        y >>= 1;
        shift++;
    }

    while (x != y) {
        if (x & 1) {
            if (y & 1) {
                if (x > y)
                    x -= y;
                else
                    y -= x;
            } else {
                y >>= 1;
            }
        } else {
            x >>= 1;
            if (y & 1) {
                if (x < y)
                    swap(x, y);
            }
        }
    }

    return x << shift;
}

template<Signed T>
constexpr T gcd(T x, T y)
{
    return gcd(static_cast<MakeUnsigned<T>>(abs(x)), static_cast<MakeUnsigned<T>>(abs(y)));
}

template<Unsigned T>
constexpr T lcm(T x, T y)
{
    if (x == 0 || y == 0)
        return 0;
    return x / gcd(x, y) * y;
}

template<Signed T>
constexpr T lcm(T x, T y)
{
    return lcm(static_cast<MakeUnsigned<T>>(abs(x)), static_cast<MakeUnsigned<T>>(abs(y)));
}

#if !defined(__SIZEOF_INT128__)
// The high word of a*b, for targets clang gives no 128-bit integer: the four 32-bit partial products,
// with the middle sum's carry folded in.
constexpr u64 multiply_high(u64 multiplicand, u64 multiplier)
{
    u64 multiplicand_high = multiplicand >> 32;
    u64 multiplicand_low = static_cast<u32>(multiplicand);
    u64 multiplier_high = multiplier >> 32;
    u64 multiplier_low = static_cast<u32>(multiplier);
    u64 low_low = multiplicand_low * multiplier_low;
    u64 high_low = multiplicand_high * multiplier_low;
    u64 low_high = multiplicand_low * multiplier_high;
    u64 middle = high_low + (low_low >> 32) + static_cast<u32>(low_high);
    return multiplicand_high * multiplier_high + (middle >> 32) + (low_high >> 32);
}
#endif

constexpr bool multiply_divide_would_overflow(u64 multiplicand, u64 multiplier, u64 divisor)
{
    VERIFY(divisor != 0);
#if defined(__SIZEOF_INT128__)
    auto product = static_cast<unsigned __int128>(multiplicand) * multiplier;
    return static_cast<u64>(product >> 64) >= divisor;
#else
    return multiply_high(multiplicand, multiplier) >= divisor;
#endif
}

constexpr u64 multiply_divide(u64 multiplicand, u64 multiplier, u64 divisor)
{
    VERIFY(!multiply_divide_would_overflow(multiplicand, multiplier, divisor));
#if defined(__SIZEOF_INT128__)
    auto product = static_cast<unsigned __int128>(multiplicand) * multiplier;

#    if ARCH(X86_64)
    // x86-64 divides the whole product in one instruction, which faults unless the quotient fits in 64 bits.
    if !consteval {
        u64 quotient = 0;
        u64 remainder = 0;
        asm("divq %[divisor]"
            : "=a"(quotient), "=d"(remainder)
            : [divisor] "r"(divisor), "a"(static_cast<u64>(product)), "d"(static_cast<u64>(product >> 64)));
        return quotient;
    }
#    endif
    return static_cast<u64>(product / divisor);
#else
    // The quotient fits in 64 bits because would_overflow said the high word of the product is below the
    // divisor, so the product divided here long-division style, one bit at a time over both words, keeps
    // its remainder below the divisor in a word.
    u64 high = multiply_high(multiplicand, multiplier);
    u64 low = multiplicand * multiplier;
    u64 quotient = 0;
    u64 remainder = 0;
    for (int bit = 127; bit >= 0; --bit) {
        u64 in = bit >= 64 ? (high >> (bit - 64)) & 1 : (low >> bit) & 1;
        // The remainder stays below the divisor, so doubled it stays below twice the divisor: a shift out
        // of the word means the value passed 2^64, which is past any divisor, and subtracting wraps to the
        // same low word as subtracting from 2^64 plus the shifted bits.
        bool carried = (remainder >> 63) != 0;
        u64 shifted = (remainder << 1) | in;
        if (carried || shifted >= divisor) {
            remainder = shifted - divisor;
            quotient |= u64 { 1 } << bit;
        } else {
            remainder = shifted;
        }
    }
    return quotient;
#endif
}

}
