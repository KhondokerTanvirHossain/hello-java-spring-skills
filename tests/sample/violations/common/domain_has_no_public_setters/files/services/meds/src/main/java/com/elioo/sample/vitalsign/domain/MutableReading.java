package com.elioo.sample.vitalsign.domain;

/** Violation: a domain object whose value can change after its rules ran. */
public final class MutableReading {

    private int value;

    private MutableReading(int value) {
        this.value = value;
    }

    public static MutableReading of(int value) {
        return new MutableReading(value);
    }

    public int getValue() {
        return value;
    }

    public void setValue(int value) {
        this.value = value;
    }
}
