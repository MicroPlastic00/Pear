// SPDX-License-Identifier: GPL-3.0-or-later
package dev.idroid.panel;

import java.text.Normalizer;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * What Pear Assistant understands, in English and Polish: a timer of a spoken length, and
 * opening an iOS app by its name. Plain Java with no Android in it, so that
 * tests/assistant/run.sh checks it on a computer.
 *
 * <p>Text is folded first (lower case, no diacritics, 'ł' as 'l', punctuation as spaces), so
 * "Otwórz Pogodę" and "otworz pogode" are the same request.
 */
final class AssistantCommands {
    static final int UNKNOWN = 0, TIMER = 1, OPEN = 2, TIMER_NO_LENGTH = 3;

    /** One recognized request: a timer's length in seconds, or the app name as heard. */
    static final class Command {
        final int kind;
        final int seconds;
        final String app;

        Command(int kind, int seconds, String app) {
            this.kind = kind;
            this.seconds = seconds;
            this.app = app;
        }

        @Override public String toString() {
            return kind == TIMER ? "TIMER " + seconds : kind == OPEN ? "OPEN " + app
                    : kind == TIMER_NO_LENGTH ? "TIMER ?" : "UNKNOWN";
        }
    }

    private AssistantCommands() { }

    static String fold(String s) {
        String t = s.toLowerCase(Locale.ROOT).replace('ł', 'l');
        t = Normalizer.normalize(t, Normalizer.Form.NFD).replaceAll("\\p{M}+", "");
        // "1:30" is a minute and a half, before the colon goes with the rest of the punctuation.
        t = t.replaceAll("(\\d+):(\\d\\d)", "$1 min $2 s");
        t = t.replaceAll("(\\d),(\\d)", "$1.$2");
        return t.replaceAll("[^a-z0-9.]+", " ").replaceAll("(?<![0-9])\\.|\\.(?![0-9])", " ").trim()
                .replaceAll(" +", " ");
    }

    private static final Map<String, Integer> NUMBERS = new HashMap<>();
    private static final Map<String, Integer> UNITS = new HashMap<>();
    private static final Set<String> TIMER_WORDS = new HashSet<>(Arrays.asList(
            "timer", "timers", "countdown", "minutnik", "minutnika", "minutnikiem", "timera",
            "odliczanie", "odliczania", "stoper", "stopera"));
    private static final String[] OPEN_VERBS = {
            "open up", "open", "launch", "start", "run", "go to", "show me", "show", "switch to",
            "bring up", "otworz", "uruchom", "wlacz", "odpal", "pokaz", "przejdz do", "idz do",
            "wejdz do", "wejdz w", "otwieraj"};
    private static final Set<String> FILLER = new HashSet<>(Arrays.asList(
            "hey", "pear", "please", "can", "you", "could", "would", "prosze", "czy", "mozesz",
            "mozna", "hej", "ok", "okay"));
    private static final Set<String> APP_WORDS = new HashSet<>(Arrays.asList(
            "the", "app", "application", "aplikacje", "aplikacja", "aplikacji", "apke", "apka",
            "appke", "program", "for", "me", "dla", "mnie", "please", "prosze"));

    static {
        String[] en = {"zero", "one", "two", "three", "four", "five", "six", "seven", "eight",
                "nine", "ten", "eleven", "twelve", "thirteen", "fourteen", "fifteen", "sixteen",
                "seventeen", "eighteen", "nineteen"};
        for (int i = 0; i < en.length; i++) NUMBERS.put(en[i], i);
        String[] enTens = {"twenty", "thirty", "forty", "fifty", "sixty", "seventy", "eighty", "ninety"};
        for (int i = 0; i < enTens.length; i++) NUMBERS.put(enTens[i], 20 + 10 * i);
        NUMBERS.put("hundred", 100);
        String[][] pl = {{"zero"}, {"jeden", "jedna", "jedno", "jednej", "jednego"},
                {"dwa", "dwie", "dwoch"}, {"trzy", "trzech"}, {"cztery", "czterech"},
                {"piec", "pieciu"}, {"szesc"}, {"siedem"}, {"osiem"}, {"dziewiec"}, {"dziesiec"},
                {"jedenascie"}, {"dwanascie"}, {"trzynascie"}, {"czternascie"}, {"pietnascie"},
                {"szesnascie"}, {"siedemnascie"}, {"osiemnascie"}, {"dziewietnascie"}};
        for (int i = 0; i < pl.length; i++) for (String w : pl[i]) NUMBERS.put(w, i);
        String[] plTens = {"dwadziescia", "trzydziesci", "czterdziesci", "piecdziesiat",
                "szescdziesiat", "siedemdziesiat", "osiemdziesiat", "dziewiecdziesiat"};
        for (int i = 0; i < plTens.length; i++) NUMBERS.put(plTens[i], 20 + 10 * i);
        NUMBERS.put("sto", 100);
        for (String w : new String[]{"s", "sec", "secs", "second", "seconds", "sek", "sekunda",
                "sekunde", "sekundy", "sekund", "sekundke"}) UNITS.put(w, 1);
        for (String w : new String[]{"m", "min", "mins", "minute", "minutes", "minuta", "minuty",
                "minut", "minutke", "minutki"}) UNITS.put(w, 60);
        for (String w : new String[]{"h", "hr", "hrs", "hour", "hours", "godz", "godzina",
                "godzine", "godziny", "godzin", "godzinke"}) UNITS.put(w, 3600);
        for (String w : new String[]{"kwadrans", "kwadranse", "kwadransy", "kwadransow"}) UNITS.put(w, 900);
    }

    private static Double number(String t) {
        if (t.matches("\\d+(\\.\\d+)?")) return Double.valueOf(t);
        Integer n = NUMBERS.get(t);
        return n == null ? null : n.doubleValue();
    }

    private static boolean half(String t) {
        return t.equals("half") || t.equals("pol");
    }

    /** A spoken length in seconds ("5 minutes", "półtorej godziny", "an hour and a half"), or 0. */
    static int duration(String folded) {
        String[] tok = folded.isEmpty() ? new String[0] : folded.split(" ");
        double total = 0, lastUnit = 0;
        Double num = null;
        boolean unitSeen = false;
        for (int i = 0; i < tok.length; i++) {
            String t = tok[i];
            String next = i + 1 < tok.length ? tok[i + 1] : "";
            Double n = number(t);
            if (n != null) {
                if (num == null) num = n;
                else if (n == 100 && num < 100) num *= 100;
                else if (num >= 20 && num < 100 && num % 10 == 0 && n < 10) num += n;
                else if (num >= 100 && num % 100 == 0 && n < 100) num += n;
                else num = n;
                continue;
            }
            if ((t.equals("a") || t.equals("an")) && num == null
                    && (UNITS.containsKey(next) || half(next) || next.equals("quarter"))) {
                num = 1.0;
                continue;
            }
            if (t.equals("and") || t.equals("i") || t.equals("oraz")) {
                int k = i + 1;
                if (k < tok.length && tok[k].equals("a")) k++;
                if (k < tok.length && half(tok[k])) {
                    if (num != null) num += 0.5;
                    else if (lastUnit > 0) total += 0.5 * lastUnit;
                    i = k;
                }
                continue;
            }
            if (half(t)) { num = num == null ? 0.5 : num * 0.5; continue; }
            if (t.equals("quarter")) { num = (num == null ? 1 : num) * 0.25; continue; }
            if (t.equals("poltorej") || t.equals("poltora")) { num = 1.5; continue; }
            Integer unit = UNITS.get(t);
            if (unit != null) {
                // "m", "s" and "h" alone are letters more often than units: only after a number.
                if (t.length() == 1 && num == null) continue;
                total += (num == null ? 1 : num) * unit;
                lastUnit = unit;
                num = null;
                unitSeen = true;
            }
        }
        if (num != null) {
            if (lastUnit >= 3600) total += num * 60;       // "1 hour 30"
            else if (lastUnit >= 60) total += num;          // "2 minutes 30"
            else if (!unitSeen) total += num * 60;          // "a timer for 10": minutes
        }
        return (int) Math.round(Math.min(total, 24 * 3600));
    }

    private static boolean has(String[] tok, Set<String> words) {
        for (String t : tok) if (words.contains(t)) return true;
        return false;
    }

    static Command parse(String text) {
        String f = fold(text);
        // What one says to get its attention, or to be polite, before the request.
        List<String> words = new ArrayList<>(Arrays.asList(f.isEmpty() ? new String[0] : f.split(" ")));
        while (!words.isEmpty() && FILLER.contains(words.get(0))) words.remove(0);
        f = String.join(" ", words);
        String[] tok = words.toArray(new String[0]);
        boolean timer = has(tok, TIMER_WORDS) || f.startsWith("odlicz") || f.startsWith("count down");
        if (timer) {
            int s = duration(f);
            return s > 0 ? new Command(TIMER, s, null) : new Command(TIMER_NO_LENGTH, 0, null);
        }
        for (String verb : OPEN_VERBS) {
            if (f.equals(verb) || !f.startsWith(verb + " ")) continue;
            // "App Store" is a name, not the word "app" before "store".
            String named = f.substring(verb.length() + 1).replace("app store", "app_store");
            List<String> rest = new ArrayList<>(Arrays.asList(named.split(" ")));
            while (!rest.isEmpty() && APP_WORDS.contains(rest.get(0))) rest.remove(0);
            while (!rest.isEmpty() && APP_WORDS.contains(rest.get(rest.size() - 1))) rest.remove(rest.size() - 1);
            if (rest.isEmpty()) break;
            return new Command(OPEN, 0, String.join(" ", rest).replace("app_store", "app store"));
        }
        return new Command(UNKNOWN, 0, null);
    }

    // ---- Apps -----------------------------------------------------------------------------

    /** An iOS app as the guest lists it: its bundle identifier and the name under its icon. */
    static final class App {
        final String bundle, name;

        App(String bundle, String name) {
            this.bundle = bundle;
            this.name = name;
        }

        @Override public String toString() {
            return name + " (" + bundle + ")";
        }
    }

    /** iOS's own apps, for when the guest's list is not there, and their names in Polish. */
    static final String[][] SYSTEM_APPS = {
            {"com.apple.calculator", "Calculator", "kalkulator"},
            {"com.apple.Preferences", "Settings", "ustawienia"},
            {"com.apple.camera", "Camera", "aparat", "kamera"},
            {"com.apple.mobileslideshow", "Photos", "zdjecia", "galeria"},
            {"com.apple.mobiletimer", "Clock", "zegar", "zegarek"},
            {"com.apple.MobileSMS", "Messages", "wiadomosci", "sms"},
            {"com.apple.Maps", "Maps", "mapy"},
            {"com.apple.weather", "Weather", "pogoda"},
            {"com.apple.Music", "Music", "muzyka"},
            {"com.apple.mobilenotes", "Notes", "notatki"},
            {"com.apple.reminders", "Reminders", "przypomnienia"},
            {"com.apple.mobilecal", "Calendar", "kalendarz"},
            {"com.apple.DocumentsApp", "Files", "pliki"},
            {"com.apple.mobilesafari", "Safari", "przegladarka"},
            {"com.apple.mobilemail", "Mail", "poczta"},
            {"com.apple.mobilephone", "Phone", "telefon"},
            {"com.apple.MobileAddressBook", "Contacts", "kontakty"},
            {"com.apple.AppStore", "App Store", "sklep"},
            {"com.apple.Health", "Health", "zdrowie"},
            {"com.apple.Passbook", "Wallet", "portfel"},
            {"com.apple.VoiceMemos", "Voice Memos", "dyktafon", "notatki glosowe"},
            {"com.apple.shortcuts", "Shortcuts", "skroty"},
            {"com.apple.Translate", "Translate", "tlumacz"},
            {"com.apple.compass", "Compass", "kompas"},
            {"com.apple.measure", "Measure", "miarka"},
            {"com.apple.Magnifier", "Magnifier", "lupa"},
            {"com.apple.podcasts", "Podcasts", "podcasty"},
            {"com.apple.iBooks", "Books", "ksiazki"},
            {"com.apple.Home", "Home", "dom"},
            {"com.apple.tips", "Tips", "porady"},
            {"com.apple.findmy", "Find My", "znajdz", "lokalizator"},
            {"com.apple.stocks", "Stocks", "gielda"},
            {"com.apple.Fitness", "Fitness", "aktywnosc"},
            {"com.apple.journal", "Journal", "dziennik"},
            {"com.apple.Passwords", "Passwords", "hasla"},
            {"com.apple.freeform", "Freeform"},
            {"com.apple.tv", "TV", "telewizja"},
    };

    static List<App> systemApps() {
        List<App> apps = new ArrayList<>();
        for (String[] a : SYSTEM_APPS) apps.add(new App(a[0], a[1]));
        return apps;
    }

    private static int distance(String a, String b) {
        int[] prev = new int[b.length() + 1], cur = new int[b.length() + 1];
        for (int j = 0; j <= b.length(); j++) prev[j] = j;
        for (int i = 1; i <= a.length(); i++) {
            cur[0] = i;
            for (int j = 1; j <= b.length(); j++) {
                int cost = a.charAt(i - 1) == b.charAt(j - 1) ? 0 : 1;
                cur[j] = Math.min(Math.min(cur[j - 1] + 1, prev[j] + 1), prev[j - 1] + cost);
            }
            int[] t = prev; prev = cur; cur = t;
        }
        return prev[b.length()];
    }

    private static double similar(String heard, String name) {
        if (heard.isEmpty() || name.isEmpty()) return 0;
        if (heard.equals(name)) return 1;
        String a = heard.replace(" ", ""), b = name.replace(" ", "");
        if (a.equals(b)) return 0.98;
        double s = 1 - (double) distance(a, b) / Math.max(a.length(), b.length());
        // "Discord" heard for "Discord Canary", a word's ending changed by the case ("pogode").
        if (a.length() >= 4 && (b.startsWith(a) || a.startsWith(b))) s = Math.max(s, 0.86);
        return s;
    }

    /** The app the user named, or null: by the names iOS shows, then by the Polish ones. */
    static App findApp(String heard, List<App> apps) {
        String h = fold(heard);
        App best = null;
        double score = 0;
        for (App app : apps) {
            double s = similar(h, fold(app.name));
            if (s > score) { score = s; best = app; }
        }
        for (String[] sys : SYSTEM_APPS) {
            for (int k = 1; k < sys.length; k++) {
                double s = similar(h, fold(sys[k])) - 0.01;  // the installed name wins a tie
                if (s <= score) continue;
                App installed = null;
                for (App app : apps) if (app.bundle.equals(sys[0])) installed = app;
                if (installed == null && !apps.isEmpty()) continue;
                score = s;
                best = installed != null ? installed : new App(sys[0], sys[1]);
            }
        }
        return score >= 0.72 ? best : null;
    }

    // ---- Replies --------------------------------------------------------------------------

    /** Polish has three plural forms: 1 minutę, 2-4 minuty (not 12-14), 5+ minut. */
    private static String pl(int n, String one, String few, String many) {
        if (n == 1) return n + " " + one;
        int d = n % 10, t = n % 100;
        return n + " " + (d >= 2 && d <= 4 && (t < 12 || t > 14) ? few : many);
    }

    static String length(int seconds, boolean polish) {
        int h = seconds / 3600, m = seconds % 3600 / 60, s = seconds % 60;
        List<String> parts = new ArrayList<>();
        if (polish) {
            if (h > 0) parts.add(pl(h, "godzinę", "godziny", "godzin"));
            if (m > 0) parts.add(pl(m, "minutę", "minuty", "minut"));
            if (s > 0) parts.add(pl(s, "sekundę", "sekundy", "sekund"));
            return String.join(" i ", parts);
        }
        if (h > 0) parts.add(h + (h == 1 ? " hour" : " hours"));
        if (m > 0) parts.add(m + (m == 1 ? " minute" : " minutes"));
        if (s > 0) parts.add(s + (s == 1 ? " second" : " seconds"));
        return String.join(" and ", parts);
    }

    /** "1:00", "1:30:00": what the timer's chip shows. */
    static String clock(int seconds) {
        int h = seconds / 3600, m = seconds % 3600 / 60, s = seconds % 60;
        return h > 0 ? String.format(Locale.ROOT, "%d:%02d:%02d", h, m, s)
                : String.format(Locale.ROOT, "%d:%02d", m, s);
    }
}
