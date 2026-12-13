package io.hyperfoil.tools.jjq.quarkus.test;

/** View marker classes shared by the issue #297 REST fixtures. */
public interface Views {

    /** Public projection. */
    interface Public {
    }

    /** Internal projection extends the public one. */
    interface Internal extends Public {
    }
}
