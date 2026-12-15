package org.slackerdb.dbflink.sinker.copy;

import org.junit.jupiter.api.Test;

import java.math.BigDecimal;

import static org.junit.jupiter.api.Assertions.assertEquals;

class PgNumericTest {

    private static BigDecimal roundTrip(BigDecimal v) {
        CopyBuffer b = new CopyBuffer(64);
        PgNumeric.write(v, b);
        int len = ((b.array()[0] & 0xFF) << 24) | ((b.array()[1] & 0xFF) << 16) | ((b.array()[2] & 0xFF) << 8)
                | (b.array()[3] & 0xFF);
        assertEquals(b.size() - 4, len);
        return PgNumeric.read(b.array(), 4);
    }

    @Test
    void encodesLikePostgres() {
        String[] values = {"0", "0.000", "1", "-1", "9999", "10000", "10001", "12345.678", "-12345.678",
                "0.0001", "0.00001", "-0.5", "100000000", "123456789012345678901234567890.123456789",
                "1E+5", "18446744073709551615", "-170141183460469231731687303715884105728", "3.14159265358979"};
        for (String s : values) {
            BigDecimal v = new BigDecimal(s);
            BigDecimal expected = v.scale() < 0 ? v.setScale(0) : v;
            assertEquals(expected, roundTrip(v), s);
        }
    }

    @Test
    void zeroHasNoDigits() {
        CopyBuffer b = new CopyBuffer(16);
        PgNumeric.write(new BigDecimal("0.00"), b);
        // len=8, ndigits=0, weight=0, sign=0, dscale=2
        assertEquals(12, b.size());
        assertEquals(2, b.array()[11]);
    }
}
