package com.elioo.appointment.core.flags;

import java.text.ParseException;
import java.text.SimpleDateFormat;
import java.time.Clock;
import java.time.DayOfWeek;
import java.time.LocalTime;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Calendar;
import java.util.Collections;
import java.util.Date;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TimeZone;

import org.ff4j.core.FeatureStore;
import org.ff4j.core.FlippingExecutionContext;
import org.ff4j.core.FlippingStrategy;
import org.ff4j.strategy.time.OfficeHourStrategy;

/**
 * ff4j 3.0.0's {@link OfficeHourStrategy}, with the same parsing and matching and no shared state
 * (P41). ff4j's class formats dates with a static {@code SimpleDateFormat} on the request path and
 * its {@code HourInterval} rewrites its own fields on every match, so concurrent checks race; this
 * one parses once, at construction, with formats local to the constructor, and only reads
 * afterwards.
 *
 * <p><b>Zone: the service {@link Clock}'s zone</b> (UTC with the kit's {@code ClockConfig}), for the
 * hours, the day of the week and the {@code yyyy-MM-dd} key of public holidays and special
 * openings alike. ff4j itself uses the JVM's default zone.
 *
 * <p>As in ff4j: {@code monday}…{@code sunday} hold comma-separated {@code HH:mm-HH:mm} intervals
 * (missing or empty: closed that day; bounds given in the wrong order are swapped; open strictly
 * after the start and strictly before the end); {@code publicHolidays} is a comma-separated list
 * of {@code yyyy-MM-dd} days, closed; {@code specialOpenings} is a {@code ;}-separated list of
 * {@code [intervals]@yyyy-MM-dd}, which win over the week and the holidays. Dates and hours are
 * read leniently, as ff4j's {@code SimpleDateFormat} reads them, in {@link Locale#ROOT} whatever
 * the JVM's default locale (a locale with other digits would never match a holiday). An
 * {@code overridedDate}
 * ({@code Calendar}) in the execution context replaces "now".
 */
final class LocalOfficeHourStrategy implements FlippingStrategy {

    private static final long serialVersionUID = 1L;
    private static final String DATE = "yyyy-MM-dd";
    private static final String PUBLIC_HOLIDAYS = "publicHolidays";
    private static final String SPECIAL_OPENINGS = "specialOpenings";

    private final Map<String, String> initParams;
    private final Clock clock;
    private final transient DateTimeFormatter dateKey;
    private final transient Map<DayOfWeek, List<Interval>> week;
    private final transient Map<String, List<Interval>> special;
    private final transient Set<String> holidays;

    LocalOfficeHourStrategy(Map<String, String> initParams, Clock clock) {
        this.initParams = Collections.unmodifiableMap(new HashMap<>(initParams));
        this.clock = clock;
        ZoneId zone = clock.getZone();
        this.dateKey = DateTimeFormatter.ofPattern(DATE, Locale.ROOT).withZone(zone);
        SimpleDateFormat dates = format(DATE, zone);
        SimpleDateFormat hours = format("HH:mm", zone);

        Map<DayOfWeek, List<Interval>> weekTable = new EnumMap<>(DayOfWeek.class);
        for (DayOfWeek day : DayOfWeek.values()) {
            weekTable.put(day, intervals(initParams.get(day.name().toLowerCase(Locale.ROOT)), hours, zone));
        }
        Set<String> closedDays = new HashSet<>();
        if (initParams.containsKey(PUBLIC_HOLIDAYS)) {
            for (String day : initParams.get(PUBLIC_HOLIDAYS).split(",")) {
                closedDays.add(dates.format(parse(dates, day.trim())));
            }
        }
        Map<String, List<Interval>> specialTable = new HashMap<>();
        if (initParams.containsKey(SPECIAL_OPENINGS)) {
            for (String day : initParams.get(SPECIAL_OPENINGS).split(";")) {
                String[] parts = day.split("@");
                if (parts.length != 2) {
                    throw new IllegalArgumentException("Invalid special opening syntax");
                }
                String date = parts[1].trim();
                parse(dates, date);
                String bracketed = parts[0].trim();
                specialTable.put(date, intervals(bracketed.substring(1, bracketed.length() - 1), hours, zone));
            }
        }
        this.week = Collections.unmodifiableMap(weekTable);
        this.holidays = Set.copyOf(closedDays);
        this.special = Map.copyOf(specialTable);
    }

    @Override
    public void init(String featureName, Map<String, String> initParam) {
        // built whole by its constructor: nothing changes after that
    }

    @Override
    public Map<String, String> getInitParams() {
        return initParams;
    }

    @Override
    public boolean evaluate(String featureName, FeatureStore store, FlippingExecutionContext context) {
        ZonedDateTime now = ZonedDateTime.now(clock);
        if (context != null && context.containsKey(OfficeHourStrategy.OVERRIDE_DATE)) {
            Calendar overridden = (Calendar) context.getValue(OfficeHourStrategy.OVERRIDE_DATE, false);
            now = overridden.toInstant().atZone(clock.getZone());
        }
        String today = dateKey.format(now);
        if (special.containsKey(today)) {
            return matches(now, special.get(today));
        }
        if (holidays.contains(today)) {
            return false;
        }
        return matches(now, week.get(now.getDayOfWeek()));
    }

    /** Rebuilds the parsed tables after deserialization, so a copy never runs empty. */
    private Object readResolve() {
        return new LocalOfficeHourStrategy(initParams, clock);
    }

    private static boolean matches(ZonedDateTime now, List<Interval> intervals) {
        LocalTime time = now.toLocalTime().truncatedTo(ChronoUnit.MILLIS);
        for (Interval interval : intervals) {
            if (interval.from().isBefore(time) && interval.to().isAfter(time)) {
                return true;
            }
        }
        return false;
    }

    /** ff4j's {@code parseIntervalsExpression} and {@code HourInterval(String)}. */
    private static List<Interval> intervals(String expression, SimpleDateFormat hours, ZoneId zone) {
        if (expression == null || expression.isEmpty()) {
            return List.of();
        }
        List<Interval> intervals = new ArrayList<>();
        for (String chunk : expression.split(",")) {
            if (chunk.isEmpty()) {
                throw new IllegalArgumentException("Empty office-hour interval");
            }
            String[] bounds = chunk.split("-");
            if (bounds.length != 2) {
                throw new IllegalArgumentException("Invalid office-hour interval, expected HH:mm-HH:mm");
            }
            Date from = parse(hours, bounds[0]);
            Date to = parse(hours, bounds[1]);
            if (!from.before(to)) {
                Date earlier = to;
                to = from;
                from = earlier;
            }
            intervals.add(new Interval(from.toInstant().atZone(zone).toLocalTime(),
                    to.toInstant().atZone(zone).toLocalTime()));
        }
        return List.copyOf(intervals);
    }

    private static SimpleDateFormat format(String pattern, ZoneId zone) {
        SimpleDateFormat format = new SimpleDateFormat(pattern, Locale.ROOT);   // ASCII digits, as the keys
        format.setTimeZone(TimeZone.getTimeZone(zone));
        return format;
    }

    private static Date parse(SimpleDateFormat format, String text) {
        try {
            return format.parse(text);
        } catch (ParseException e) {
            throw new IllegalArgumentException("Invalid office-hour date or time", e);
        }
    }

    private record Interval(LocalTime from, LocalTime to) {}
}
