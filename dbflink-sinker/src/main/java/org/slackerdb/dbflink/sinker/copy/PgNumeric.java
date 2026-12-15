package org.slackerdb.dbflink.sinker.copy;

import java.math.BigDecimal;
import java.math.BigInteger;

/**
 * PostgreSQL {@code numeric} binary format: Int16 ndigits, Int16 weight, Int16 sign,
 * Int16 dscale, then ndigits base-10000 digits, most significant first.
 * The value is {@code sum(digit[i] * 10000^(weight - i))}.
 */
final class PgNumeric {

    private static final int NUMERIC_POS = 0x0000;
    private static final int NUMERIC_NEG = 0x4000;

    private PgNumeric() {
    }

    /** Unscaled values below this fit in a long even after scaling the fraction up to whole base-10000 digits. */
    private static final long FAST_LIMIT = 1L << 53;
    private static final long[] POW10 = {1L, 10L, 100L, 1000L};

    static void write(BigDecimal value, CopyBuffer out) {
        if (value.scale() >= 0 && value.scale() <= 1000 && value.unscaledValue().bitLength() < 54) {
            long unscaled = value.unscaledValue().longValue();
            if (unscaled > -FAST_LIMIT && unscaled < FAST_LIMIT) {
                writeLong(unscaled, value.scale(), out);
                return;
            }
        }
        writeGeneral(value, out);
    }

    /**
     * Fast path: the digits come from long arithmetic instead of a decimal string. Same bytes as
     * {@link #writeGeneral}.
     */
    private static void writeLong(long unscaled, int dscale, CopyBuffer out) {
        int sign = unscaled < 0 ? NUMERIC_NEG : NUMERIC_POS;
        long u = Math.abs(unscaled);
        int pad = (4 - dscale % 4) % 4;
        int fracGroups = (dscale + pad) / 4;
        u *= POW10[pad];
        // base-10000 digits, least significant first; at most 6 for u < 2^53 * 1000
        int[] g = new int[6];
        int n = 0;
        while (u != 0) {
            g[n++] = (int) (u % 10_000);
            u /= 10_000;
        }
        // drop trailing zero digits (least significant side)
        int low = 0;
        while (low < n && g[low] == 0) {
            low++;
        }
        int ndigits = n - low;
        int weight;
        if (ndigits == 0) {
            weight = 0;
            sign = NUMERIC_POS;
        } else {
            weight = n - 1 - fracGroups;
        }
        out.writeInt(8 + 2 * ndigits);
        out.writeShort(ndigits);
        out.writeShort(weight);
        out.writeShort(sign);
        out.writeShort(dscale);
        for (int i = n - 1; i >= low; i--) {
            out.writeShort(g[i]);
        }
    }

    static void writeGeneral(BigDecimal value, CopyBuffer out) {
        BigDecimal v = value.scale() < 0 ? value.setScale(0) : value;
        int dscale = v.scale();
        int sign = v.signum() < 0 ? NUMERIC_NEG : NUMERIC_POS;
        String digits = v.unscaledValue().abs().toString();

        String intPart;
        String fracPart;
        int intLen = digits.length() - dscale;
        if (intLen > 0) {
            intPart = digits.substring(0, intLen);
            fracPart = digits.substring(intLen);
        } else {
            intPart = "";
            fracPart = "0".repeat(-intLen) + digits;
        }
        intPart = "0".repeat((4 - intPart.length() % 4) % 4) + intPart;
        fracPart = fracPart + "0".repeat((4 - fracPart.length() % 4) % 4);
        String all = intPart + fracPart;

        int groups = all.length() / 4;
        int[] g = new int[groups];
        for (int i = 0; i < groups; i++) {
            g[i] = Integer.parseInt(all, i * 4, i * 4 + 4, 10);
        }
        int weight = intPart.length() / 4 - 1;
        int start = 0;
        while (start < groups && g[start] == 0) {
            start++;
            weight--;
        }
        int end = groups;
        while (end > start && g[end - 1] == 0) {
            end--;
        }
        int ndigits = end - start;
        if (ndigits == 0) {
            weight = 0;
            sign = NUMERIC_POS;
        }
        if (ndigits > Short.MAX_VALUE || weight > Short.MAX_VALUE || weight < Short.MIN_VALUE) {
            throw new IllegalArgumentException("DECIMAL value is too large for PostgreSQL numeric: " + value);
        }
        out.writeInt(8 + 2 * ndigits);
        out.writeShort(ndigits);
        out.writeShort(weight);
        out.writeShort(sign);
        out.writeShort(dscale);
        for (int i = start; i < end; i++) {
            out.writeShort(g[i]);
        }
    }

    /** Inverse of {@link #write}, for tests. */
    static BigDecimal read(byte[] b, int off) {
        int ndigits = s(b, off);
        int weight = (short) s(b, off + 2);
        int sign = s(b, off + 4);
        int dscale = s(b, off + 6);
        BigInteger acc = BigInteger.ZERO;
        BigInteger base = BigInteger.valueOf(10000);
        for (int i = 0; i < ndigits; i++) {
            acc = acc.multiply(base).add(BigInteger.valueOf(s(b, off + 8 + 2 * i)));
        }
        // acc holds digits with the last one at 10000^(weight - ndigits + 1)
        BigDecimal r = new BigDecimal(acc).scaleByPowerOfTen(4 * (weight - ndigits + 1));
        r = r.setScale(dscale, java.math.RoundingMode.UNNECESSARY);
        return sign == NUMERIC_NEG ? r.negate() : r;
    }

    private static int s(byte[] b, int off) {
        return ((b[off] & 0xFF) << 8) | (b[off + 1] & 0xFF);
    }
}
