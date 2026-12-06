package com.elioo.gateway.auth.firebase;

import com.google.firebase.auth.FirebaseAuthException;

/** Verifies a Firebase ID token, revocation included, and returns the uid. Blocking: never call it on an event loop. */
@FunctionalInterface
public interface FirebaseVerifier {

    String verify(String token) throws FirebaseAuthException;
}
