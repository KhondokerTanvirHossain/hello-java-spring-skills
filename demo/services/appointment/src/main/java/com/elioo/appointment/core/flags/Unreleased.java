package com.elioo.appointment.core.flags;

import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * Marks a controller method whose API is not released: the route gate answers it exactly like a
 * route that does not exist (404 {@code HTTP_404}) until its feature flag exists and is on
 * (P41). A released route needs no marker: with no flag it answers normally.
 */
@Target(ElementType.METHOD)
@Retention(RetentionPolicy.RUNTIME)
public @interface Unreleased {}
