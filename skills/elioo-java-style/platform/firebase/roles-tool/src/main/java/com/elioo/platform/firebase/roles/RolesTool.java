package com.elioo.platform.firebase.roles;

import java.io.IOException;
import java.io.PrintStream;
import java.util.Map;

import com.google.auth.oauth2.GoogleCredentials;
import com.google.firebase.FirebaseApp;
import com.google.firebase.FirebaseOptions;
import com.google.firebase.auth.FirebaseAuth;

/** Entry point of the role tool: reads the service-account key from GOOGLE_APPLICATION_CREDENTIALS. */
public final class RolesTool {

    private static final String CREDENTIALS = "GOOGLE_APPLICATION_CREDENTIALS";

    private RolesTool() {}

    public static void main(String[] args) {
        System.exit(launch(System.getenv(), args, System.out, System.err));
    }

    static int launch(Map<String, String> env, String[] args, PrintStream out, PrintStream err) {
        String key = env.get(CREDENTIALS);
        if (key == null || key.isBlank()) {
            err.println(CREDENTIALS + " is not set: point it at the service-account key");
            return 2;
        }
        try {
            FirebaseOptions options = FirebaseOptions.builder()
                    .setCredentials(GoogleCredentials.getApplicationDefault())
                    .build();
            FirebaseApp app = FirebaseApp.initializeApp(options);
            return new RolesCommand(FirebaseAuth.getInstance(app), out, err).run(args);
        } catch (IOException e) {
            err.println("cannot read the service-account key named by " + CREDENTIALS + ": " + e.getClass().getSimpleName());
            return 1;
        }
    }
}
