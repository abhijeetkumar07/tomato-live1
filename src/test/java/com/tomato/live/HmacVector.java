package com.tomato.live;

/** hex(HMAC-SHA256("whsec_aiopen_r2_test", "1700000000.{}")), computed with Python's hmac module. */
final class HmacVector {
    static final String EXPECTED = "eda78f25831215c27d265419d51a01f5fcb1ef1d4bf861a4f51732df54378fa0";

    private HmacVector() {}
}
