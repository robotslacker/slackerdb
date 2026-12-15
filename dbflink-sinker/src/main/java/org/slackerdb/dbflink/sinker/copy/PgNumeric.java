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

    static void write(BigDecimal value, CopyBuffer out) {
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
