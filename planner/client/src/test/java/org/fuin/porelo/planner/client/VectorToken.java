package org.fuin.porelo.planner.client;

/**
 * The planner's task-request vector (the app's test resource task-request/vector.json), its token
 * and form, copied on purpose: the jar is held to the vector apart from the app's own test of it.
 */
final class VectorToken {

    /** The vector's planner token. */
    static final String TEXT = "vector-test-planner-token-1-AAAAAAAAAAAAAAAAAAAA";

    /** The vector's form, as hex. */
    static final String FORM_HEX =
            "706f72656c6f2d736572766963652d706c616e6e65722d7461736b2d726571756573742d310000000004504f5354000000182f70726f6a656374732f77616c6b3335372f7374617465730000000f3132372e302e302e313a3437313233000000106170706c69636174696f6e2f6a736f6e000000202ebdaf2d85bb21efd9a11d14abeeed0eb79885bd4e007b1c48f6af5461a698610000000a3137363435303030303000000010101112131415161718191a1b1c1d1e1f00000020c06592f1b93821f34123de8979fb53eb6ab18e64bb7ae418085e3076f013fe96";

    private VectorToken() {}
}
