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
//@Profile("fifteen-min")
//public class FifteenMinTickerProvider implements EventTickerProvider {
//    @Override
//    public String currentEventTicker() {
//        ZonedDateTime nowET = ZonedDateTime.now(ZoneId.of("America/New_York"));
//        int minute = nowET.getMinute();
//        int nextMinute = ((minute / 15) + 1) * 15;
//        ZonedDateTime target = (nextMinute == 60)
//                ? nowET.plusHours(1).withMinute(0).withSecond(0).withNano(0)
//                : nowET.withMinute(nextMinute).withSecond(0).withNano(0);
//        String formatted = target.format(DateTimeFormatter.ofPattern("yyMMMddHHmm").withLocale(Locale.ENGLISH)).toUpperCase();
//        return "KXBTC15M-" + formatted;
//    }
//}
