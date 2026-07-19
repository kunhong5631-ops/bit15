//package com.Bean;
//
//import com.Interface.EventTickerProvider;
//import org.springframework.context.annotation.Profile;
//import org.springframework.stereotype.Service;
//
//import java.time.ZoneId;
//import java.time.ZonedDateTime;
//import java.time.format.DateTimeFormatter;
//import java.util.Locale;
//
//@Service
//@Profile("one-hour")
//public class OneHourTickerProvider implements EventTickerProvider {
//    @Override
//    public String currentEventTicker() {
//        ZonedDateTime nowET = ZonedDateTime.now(ZoneId.of("America/New_York"));
//        ZonedDateTime target = nowET.plusHours(1).withMinute(0).withSecond(0).withNano(0);
//        String formatted = target.format(DateTimeFormatter.ofPattern("yyMMMddHH").withLocale(Locale.ENGLISH)).toUpperCase();
//        return "KXBTCD-" + formatted;
//    }
//}