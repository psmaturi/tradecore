package com.tradecore.bots;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;

/**
 * Starts market makers and random traders against a running server.
 * <pre>
 *   java -cp target/tradecore.jar com.tradecore.bots.BotMain
 *        [--host=localhost] [--port=9000] [--traders=4] [--makers=1]
 *        [--rate=500] [--seconds=30] [--symbols=TCS,INFY,RELIANCE,HDFC]
 * </pre>
 */
public final class BotMain {

    private BotMain() {
    }

    public static void main(String[] args) throws Exception {
        String host = "localhost";
        int port = 9000;
        int traders = 4;
        int makers = 1;
        int rate = 500;
        int seconds = 30;
        List<String> symbols = List.of("TCS", "INFY", "RELIANCE", "HDFC");
        for (String a : args) {
            String v = a.substring(a.indexOf('=') + 1);
            if (a.startsWith("--host=")) host = v;
            else if (a.startsWith("--port=")) port = Integer.parseInt(v);
            else if (a.startsWith("--traders=")) traders = Integer.parseInt(v);
            else if (a.startsWith("--makers=")) makers = Integer.parseInt(v);
            else if (a.startsWith("--rate=")) rate = Integer.parseInt(v);
            else if (a.startsWith("--seconds=")) seconds = Integer.parseInt(v);
            else if (a.startsWith("--symbols=")) symbols = Arrays.asList(v.toUpperCase(Locale.ROOT).split(","));
            else throw new IllegalArgumentException("unknown option " + a);
        }

        List<Bot> bots = new ArrayList<>();
        for (int i = 0; i < makers; i++) {
            bots.add(new MarketMakerBot("mm" + i, host, port, symbols, 3, 250));
        }
        for (int i = 0; i < traders; i++) {
            bots.add(new RandomTraderBot("trader" + i, host, port, symbols, 1000 + i, rate));
        }
        List<Thread> threads = new ArrayList<>();
        for (Bot b : bots) {
            Thread t = new Thread(b, b.name);
            t.start();
            threads.add(t);
        }
        System.out.printf(Locale.ROOT, "%d market makers + %d traders (%d orders/s each) for %d s%n",
                makers, traders, rate, seconds);
        for (int s = 1; s <= seconds; s++) {
            Thread.sleep(1000);
            if (s % 5 == 0 || s == seconds) {
                long sent = bots.stream().mapToLong(b -> b.sent.get()).sum();
                long fills = bots.stream().mapToLong(b -> b.fills.get()).sum();
                System.out.printf(Locale.ROOT, "t=%2ds sent=%,d fills=%,d%n", s, sent, fills);
            }
        }
        bots.forEach(Bot::stop);
        for (Thread t : threads) t.join(2000);
        Thread.sleep(300);                                   // let the last reports arrive
        bots.forEach(b -> System.out.println(b.stats()));
        for (Bot b : bots) b.close();
    }
}
