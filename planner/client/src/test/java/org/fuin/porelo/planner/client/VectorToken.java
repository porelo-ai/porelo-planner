package org.fuin.porelo.planner.client;

/**
 * The planner's task-request vector (the app's test resource task-request/vector.json), its run and
 * form, copied on purpose: the jar is held to the vector apart from the app's own test of it.
 */
final class VectorToken {

    /** The vector's planner token. */
    static final String TEXT = "vector-test-planner-token-1-AAAAAAAAAAAAAAAAAAAA";

    /** The vector's run, the 32 bytes GET /run answers, as hex. */
    static final String RUN_HEX =
            "202122232425262728292a2b2c2d2e2f303132333435363738393a3b3c3d3e3f";

    /** The vector's form, as hex: Host localhost, the run's SHA-256 as its eighth field. */
    static final String FORM_HEX =
            "706f72656c6f2d736572766963652d706c616e6e65722d7461736b2d726571756573742d310000000004504f5354000000182f70726f6a656374732f77616c6b3335372f737461746573000000096c6f63616c686f7374000000106170706c69636174696f6e2f6a736f6e000000202ebdaf2d85bb21efd9a11d14abeeed0eb79885bd4e007b1c48f6af5461a698610000000a3137363435303030303000000010101112131415161718191a1b1c1d1e1f0000002072dbb7336c76780023f83da4c355f2eeea85733b13d3477697917790c1229084";

    private VectorToken() {}
}
