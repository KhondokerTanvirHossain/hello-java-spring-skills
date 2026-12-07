package com.elioo.flags.api;

/**
 * The answer to a registration (§5.3): how many flags and switches it created, how many routes it
 * released, and how many it found and left as they were (a switch that only gained variants counts
 * here).
 */
public record RegistrationResult(int created, int released, int unchanged) {
}
