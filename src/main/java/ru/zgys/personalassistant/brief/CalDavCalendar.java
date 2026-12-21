package ru.zgys.personalassistant.brief;

import static ru.zgys.personalassistant.brief.Brief.MOSCOW;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.StringReader;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.DateTimeException;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.time.temporal.Temporal;
import java.time.zone.ZoneRulesException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import javax.xml.XMLConstants;
import javax.xml.parsers.DocumentBuilderFactory;
import javax.xml.parsers.ParserConfigurationException;

import net.fortuna.ical4j.data.CalendarBuilder;
import net.fortuna.ical4j.data.ParserException;
import net.fortuna.ical4j.data.UnfoldingReader;
import net.fortuna.ical4j.model.Component;
import net.fortuna.ical4j.model.Parameter;
import net.fortuna.ical4j.model.Property;
import net.fortuna.ical4j.model.TemporalAdapter;
import net.fortuna.ical4j.model.component.VEvent;
import net.fortuna.ical4j.model.parameter.TzId;
import net.fortuna.ical4j.model.property.DateProperty;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;
import org.w3c.dom.Element;
import org.xml.sax.SAXException;
import org.xml.sax.helpers.DefaultHandler;

final class CalDavCalendar {
    private static final String DAV = "DAV:";
    private static final String CALDAV = "urn:ietf:params:xml:ns:caldav";
    private static final int MAX_RESPONSE_BYTES = 8 * 1024 * 1024;
    private static final DateTimeFormatter UTC_STAMP = DateTimeFormatter
            .ofPattern("uuuuMMdd'T'HHmmss'Z'", Locale.ROOT).withZone(ZoneOffset.UTC);
    private static final DateTimeFormatter UTC_OFFSET = DateTimeFormatter.ofPattern("xx", Locale.ROOT);
    private static final MediaType XML_UTF8 = new MediaType(MediaType.APPLICATION_XML, StandardCharsets.UTF_8);

    private final RestClient client;
    private final URI url;
    private final String login;
    private final String password;

    CalDavCalendar(RestClient client, URI url, String login, String password) {
        this.client = client;
        this.url = url;
        this.login = login;
        this.password = password;
    }

    List<Meeting> oneOffMeetingsOn(LocalDate date) {
        var start = date.atStartOfDay(MOSCOW);
        var end = date.plusDays(1).atStartOfDay(MOSCOW);
        try {
            byte[] xml = client.method(HttpMethod.valueOf("REPORT")).uri(url)
                    .headers(headers -> headers.setBasicAuth(login, password, StandardCharsets.UTF_8))
                    .header("Depth", "1").contentType(XML_UTF8)
                    .body(dayQuery(start, end).getBytes(StandardCharsets.UTF_8))
                    .exchange((request, response) -> {
                        if (!response.getStatusCode().equals(HttpStatus.MULTI_STATUS)) {
                            throw new Unavailable();
                        }
                        byte[] body = response.getBody().readNBytes(MAX_RESPONSE_BYTES + 1);
                        if (body.length > MAX_RESPONSE_BYTES) {
                            throw new Unavailable();
                        }
                        return body;
                    });
            return meetings(events(xml), start.toInstant(), end.toInstant());
        } catch (RestClientException | SAXException | IOException | ParserException | ParserConfigurationException
                | IllegalArgumentException | DateTimeException ex) {
            throw new Unavailable();
        }
    }

    private static String dayQuery(ZonedDateTime start, ZonedDateTime end) {
        String offset = UTC_OFFSET.format(start);
        return """
                <c:calendar-query xmlns:c="urn:ietf:params:xml:ns:caldav" xmlns:d="DAV:">
                  <d:prop><c:calendar-data/></d:prop>
                  <c:filter><c:comp-filter name="VCALENDAR"><c:comp-filter name="VEVENT">
                    <c:time-range start="%s" end="%s"/>
                  </c:comp-filter></c:comp-filter></c:filter>
                  <c:timezone>BEGIN:VCALENDAR
                VERSION:2.0
                PRODID:-//Personal Assistant//Calendar//RU
                BEGIN:VTIMEZONE
                TZID:Europe/Moscow
                BEGIN:STANDARD
                DTSTART:19700101T000000
                TZOFFSETFROM:%s
                TZOFFSETTO:%s
                END:STANDARD
                END:VTIMEZONE
                END:VCALENDAR</c:timezone>
                </c:calendar-query>
                """.formatted(UTC_STAMP.format(start), UTC_STAMP.format(end), offset, offset);
    }

    private static List<VEvent> events(byte[] xml)
            throws ParserConfigurationException, SAXException, IOException, ParserException {
        var factory = DocumentBuilderFactory.newDefaultNSInstance();
        factory.setFeature(XMLConstants.FEATURE_SECURE_PROCESSING, true);
        factory.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
        var parser = factory.newDocumentBuilder();
        parser.setErrorHandler(new DefaultHandler());
        Element root = parser.parse(new ByteArrayInputStream(xml)).getDocumentElement();
        if (!DAV.equals(root.getNamespaceURI()) || !"multistatus".equals(root.getLocalName())) {
            throw new Unavailable();
        }
        List<VEvent> events = new ArrayList<>();
        var responses = root.getElementsByTagNameNS(DAV, "response");
        for (int i = 0; i < responses.getLength(); i++) {
            String data = calendarData((Element) responses.item(i));
            // XML parsers normalize calendar-data line endings to LF before iCalendar unfolding.
            var calendar = new CalendarBuilder().build(new UnfoldingReader(new StringReader(data), true));
            List<VEvent> resource = calendar.getComponents(Component.VEVENT);
            if (resource.isEmpty()) {
                throw new Unavailable();
            }
            events.addAll(resource);
        }
        return events;
    }

    private static String calendarData(Element response) {
        var properties = response.getElementsByTagNameNS(DAV, "propstat");
        for (int i = 0; i < properties.getLength(); i++) {
            Element propstat = (Element) properties.item(i);
            var status = propstat.getElementsByTagNameNS(DAV, "status").item(0);
            var data = propstat.getElementsByTagNameNS(CALDAV, "calendar-data").item(0);
            if (status != null && data != null && status.getTextContent().strip().matches("HTTP/\\S+\\s+200(?:\\s.*)?")
                    && !data.getTextContent().isBlank()) {
                return data.getTextContent();
            }
        }
        throw new Unavailable();
    }

    private static List<Meeting> meetings(List<VEvent> events, Instant dayStart, Instant dayEnd) {
        var series = new HashSet<String>();
        for (var event : events) {
            String uid = uid(event);
            if (event.getProperty(Property.RRULE).isPresent() || event.getProperty(Property.RDATE).isPresent()
                    || event.getProperty(Property.RECURRENCE_ID).isPresent()) {
                series.add(uid);
            }
        }
        List<Meeting> meetings = new ArrayList<>();
        for (var event : events) {
            if (series.contains(uid(event)) || "CANCELLED".equalsIgnoreCase(value(event, Property.STATUS))) {
                continue;
            }
            var startProperty = event.getDateTimeStart();
            if (startProperty == null) {
                throw new Unavailable();
            }
            var startValue = startProperty.getDate();
            boolean allDay = startValue instanceof LocalDate;
            var start = eventTime(startProperty, startValue);
            Instant startAt = start.toInstant();
            Instant endAt = eventEnd(event, start, allDay);
            if (startAt.isBefore(dayEnd) && (!startAt.isBefore(dayStart) || endAt.isAfter(dayStart))) {
                meetings.add(new Meeting(startAt, allDay, value(event, Property.SUMMARY),
                        value(event, Property.DESCRIPTION)));
            }
        }
        return meetings.stream().sorted(Comparator.comparing(Meeting::start)).toList();
    }

    private static ZonedDateTime eventTime(DateProperty<?> property, Temporal value) {
        if (value == null) {
            throw new Unavailable();
        }
        var time = TemporalAdapter.toLocalTime(value, MOSCOW);
        var tzid = property.<TzId>getParameter(Parameter.TZID);
        if (value instanceof ZonedDateTime && tzid.isPresent()) {
            try {
                // Use Java's TZDB for standard TZIDs. iCal4j still resolves calendar-specific VTIMEZONE IDs.
                return time.toLocalDateTime().atZone(ZoneId.of(tzid.get().getValue()));
            } catch (ZoneRulesException ex) {
                return time;
            }
        }
        return time;
    }

    private static Instant eventEnd(VEvent event, ZonedDateTime start, boolean allDay) {
        var end = event.getDateTimeEnd();
        if (end != null) {
            return eventTime(end, end.getDate()).toInstant();
        }
        var duration = event.getDuration();
        return (duration == null ? start.plusDays(allDay ? 1 : 0) : start.plus(duration.getDuration())).toInstant();
    }

    private static String uid(VEvent event) {
        String uid = value(event, Property.UID);
        if (uid.isBlank()) {
            throw new Unavailable();
        }
        return uid;
    }

    private static String value(VEvent event, String property) {
        return event.getProperty(property).map(Property::getValue).orElse("").strip();
    }

    record Meeting(Instant start, boolean allDay, String title, String description) {
        boolean hasDescription() {
            return description.codePoints().anyMatch(character -> !Character.isWhitespace(character)
                    && !Character.isSpaceChar(character));
        }
    }

    static final class Unavailable extends RuntimeException {}
}
