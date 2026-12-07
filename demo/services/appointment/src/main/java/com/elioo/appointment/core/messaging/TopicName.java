package com.elioo.appointment.core.messaging;

import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * A topic name (spec §5.1): {@code <service>.<entity>.v<n>} ({@code patient.patient.v1}), owned by
 * the producing service; a domain event's topic has the same form, {@code <service>.<event>.v<n>}.
 *
 * @param service the producing service
 * @param entity  the entity (or domain event) the topic carries
 * @param version the version of the topic's {@code data} shape, from 1
 */
public record TopicName(String service, String entity, int version) {

    private static final String NAME = "[a-z][a-z0-9-]*";
    private static final Pattern PART = Pattern.compile("^" + NAME + "$");
    private static final Pattern TOPIC = Pattern.compile("^(" + NAME + ")\\.(" + NAME + ")\\.v([1-9][0-9]{0,8})$");
    private static final String DEAD_LETTER = ".dlt.";
    private static final String FORM = "A topic is <service>.<entity>.v<n>, lower case, n from 1";

    public TopicName {
        if (service == null || entity == null || !PART.matcher(service).matches() || !PART.matcher(entity).matches()
                || version < 1) {
            throw new IllegalArgumentException(FORM);
        }
    }

    /** The topic named {@code topic}; anything else than {@code <service>.<entity>.v<n>} is refused. */
    public static TopicName parse(String topic) {
        Matcher matcher = topic == null ? null : TOPIC.matcher(topic);
        if (matcher == null || !matcher.matches()) {
            throw new IllegalArgumentException(FORM);
        }
        return new TopicName(matcher.group(1), matcher.group(2), Integer.parseInt(matcher.group(3)));
    }

    public String value() {
        return service + "." + entity + ".v" + version;
    }

    /** The consumer's dead-letter topic for a source topic (spec §5.4): {@code <consumer>.dlt.<source>}. */
    public static String deadLetter(String consumerService, String sourceTopic) {
        if (consumerService == null || !PART.matcher(consumerService).matches()) {
            throw new IllegalArgumentException("A consumer service name is lower case, digits and hyphens");
        }
        return consumerService + DEAD_LETTER + parse(sourceTopic).value();
    }

    /** The source topic of a dead-letter topic: the inverse of {@link #deadLetter}. */
    public static String sourceOfDeadLetter(String deadLetterTopic) {
        int at = deadLetterTopic == null ? -1 : deadLetterTopic.indexOf(DEAD_LETTER);
        if (at < 1) {
            throw new IllegalArgumentException("A dead-letter topic is <consumer>.dlt.<source topic>");
        }
        return parse(deadLetterTopic.substring(at + DEAD_LETTER.length())).value();
    }
}
