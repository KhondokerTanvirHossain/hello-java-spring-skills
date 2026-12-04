package com.elioo.platform.firebase.roles;

import java.io.PrintStream;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.regex.Pattern;

import com.google.firebase.auth.AuthErrorCode;
import com.google.firebase.auth.FirebaseAuth;
import com.google.firebase.auth.FirebaseAuthException;
import com.google.firebase.auth.UserRecord;

/**
 * Sets, shows and revokes the {@value #ROLES_CLAIM} custom claim of a Firebase user.
 *
 * <p>Exit codes: 0 done, 1 Firebase error or unknown user, 2 usage (a blank email included).
 */
public final class RolesCommand {

    public static final String ROLES_CLAIM = "roles";

    private static final Pattern ROLE_NAME = Pattern.compile("[a-z][a-z0-9-]*");
    private static final int EXIT_DONE = 0;
    private static final int EXIT_FIREBASE = 1;
    private static final int EXIT_USAGE = 2;

    private final FirebaseAuth auth;
    private final PrintStream out;
    private final PrintStream err;

    public RolesCommand(FirebaseAuth auth, PrintStream out, PrintStream err) {
        this.auth = auth;
        this.out = out;
        this.err = err;
    }

    public int run(String... args) {
        if (args.length == 0) {
            return usage();
        }
        String email = args.length > 1 ? args[1] : "";
        try {
            return switch (args[0]) {
                case "set" -> args.length == 3 ? set(email, args[2]) : usage();
                case "show" -> args.length == 2 ? show(email) : usage();
                case "revoke" -> args.length == 2 ? revoke(email) : usage();
                default -> usage();
            };
        } catch (FirebaseAuthException e) {
            return firebaseError(email, e);
        }
    }

    private int set(String email, String rolesArgument) throws FirebaseAuthException {
        if (email.isBlank()) {
            return noEmail();
        }
        Optional<List<String>> roles = parseRoles(rolesArgument);
        if (roles.isEmpty()) {
            return EXIT_USAGE;
        }
        UserRecord user = auth.getUserByEmail(email);
        Map<String, Object> claims = new LinkedHashMap<>();
        if (user.getCustomClaims() != null) {
            claims.putAll(user.getCustomClaims());
        }
        claims.put(ROLES_CLAIM, roles.get());
        auth.setCustomUserClaims(user.getUid(), claims);
        printRoles(email, user.getUid(), roles.get());
        out.println("effective at the user's next token refresh (up to 1 hour) or when the app forces one");
        return EXIT_DONE;
    }

    private int show(String email) throws FirebaseAuthException {
        if (email.isBlank()) {
            return noEmail();
        }
        UserRecord user = auth.getUserByEmail(email);
        Object claim = user.getCustomClaims() == null ? null : user.getCustomClaims().get(ROLES_CLAIM);
        List<String> roles = new ArrayList<>();
        if (claim instanceof List<?> items) {
            items.forEach(item -> roles.add(String.valueOf(item)));
        }
        printRoles(email, user.getUid(), roles);
        return EXIT_DONE;
    }

    private int revoke(String email) throws FirebaseAuthException {
        if (email.isBlank()) {
            return noEmail();
        }
        UserRecord user = auth.getUserByEmail(email);
        auth.revokeRefreshTokens(user.getUid());
        out.println("revoked refresh tokens of " + email + " (uid " + user.getUid() + "); "
                + "the gateway refuses their tokens from now on");
        return EXIT_DONE;
    }

    private void printRoles(String email, String uid, List<String> roles) {
        String shown = roles.isEmpty() ? "(none)" : String.join(",", roles);
        out.println("roles of " + email + " (uid " + uid + "): " + shown);
    }

    /** Empty when the list is empty or a name is bad; the reason is already on err. */
    private Optional<List<String>> parseRoles(String argument) {
        LinkedHashSet<String> roles = new LinkedHashSet<>();
        for (String item : argument.split(",")) {
            String role = item.trim().toLowerCase(Locale.ROOT);
            if (role.isEmpty()) {
                continue;
            }
            if (!ROLE_NAME.matcher(role).matches()) {
                err.println("bad role name '" + role + "': use lower-case letters, digits and '-', starting with a letter");
                return Optional.empty();
            }
            roles.add(role);
        }
        if (roles.isEmpty()) {
            err.println("no roles given");
            return Optional.empty();
        }
        return Optional.of(List.copyOf(roles));
    }

    private int firebaseError(String email, FirebaseAuthException e) {
        if (e.getAuthErrorCode() == AuthErrorCode.USER_NOT_FOUND) {
            err.println("no user with email " + email);
        } else {
            // Codes only: a Firebase message can carry the email or a token.
            err.println("firebase error: " + e.getErrorCode() + "/" + e.getAuthErrorCode());
        }
        return EXIT_FIREBASE;
    }

    /** Firebase refuses a blank email with an unchecked exception; it is a usage error here. */
    private int noEmail() {
        err.println("no email given");
        return EXIT_USAGE;
    }

    private int usage() {
        err.println("usage:");
        err.println("  set <email> <role,role>");
        err.println("  show <email>");
        err.println("  revoke <email>");
        return EXIT_USAGE;
    }
}
