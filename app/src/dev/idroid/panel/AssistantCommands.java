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
import java.util.Random;
import java.util.Set;

/**
 * What Pear Assistant understands, in English and Polish: a timer of a spoken length, opening
 * an iOS app by its name, the time, date and battery, the flashlight, the volume and the music
 * playing, sums and unit conversions, and small talk. Plain Java with no Android in it, so
 * that tests/android/AssistantCommandsTest.java checks it on a computer.
 *
 * <p>Text is folded first (lower case, no diacritics, 'ł' as 'l', punctuation as spaces), so
 * "Otwórz Pogodę" and "otworz pogode" are the same request.
 */
final class AssistantCommands {
    static final int UNKNOWN = 0, TIMER = 1, OPEN = 2, TIMER_NO_LENGTH = 3, TIME = 4, DATE = 5,
            BATTERY = 6, TORCH = 7, VOLUME = 8, MEDIA = 9, MATH = 10, CONVERT = 11, CHAT = 12,
            CANCEL = 13;
    /** TORCH's arg. */
    static final int OFF = 0, ON = 1, TOGGLE = 2;
    /** VOLUME's arg (SET: to `seconds` percent). */
    static final int UP = 1, DOWN = 2, MUTE = 3, UNMUTE = 4, SET = 5;
    /** MEDIA's arg. */
    static final int PLAY = 1, PAUSE = 2, NEXT = 3, PREVIOUS = 4;

    /**
     * One recognized request: a timer's length in seconds, the app name as heard, what to do
     * (arg), a sum's or a conversion's numbers, or a small-talk topic.
     */
    static final class Command {
        final int kind;
        final int seconds;
        final String app;
        int arg;
        double value, result;
        Unit from, to;
        String topic;

        Command(int kind, int seconds, String app) {
            this.kind = kind;
            this.seconds = seconds;
            this.app = app;
        }

        static Command of(int kind, int arg) {
            Command c = new Command(kind, 0, null);
            c.arg = arg;
            return c;
        }

        static Command chat(String topic) {
            Command c = new Command(CHAT, 0, null);
            c.topic = topic;
            return c;
        }

        @Override public String toString() {
            switch (kind) {
                case TIMER: return "TIMER " + seconds;
                case OPEN: return "OPEN " + app;
                case TIMER_NO_LENGTH: return "TIMER ?";
                case TIME: return "TIME";
                case DATE: return "DATE";
                case BATTERY: return "BATTERY";
                case TORCH: return "TORCH " + (arg == ON ? "on" : arg == OFF ? "off" : "toggle");
                case VOLUME: return "VOLUME " + (arg == UP ? "up" : arg == DOWN ? "down" : arg == MUTE ? "mute"
                        : arg == UNMUTE ? "unmute" : seconds + "%");
                case MEDIA: return "MEDIA " + (arg == PLAY ? "play" : arg == PAUSE ? "pause" : arg == NEXT ? "next" : "previous");
                case MATH: return "MATH " + format(result, false);
                case CONVERT: return "CONVERT " + format(value, false) + " " + from.id + " " + to.id + " " + format(result, false);
                case CHAT: return "CHAT " + topic;
                case CANCEL: return "CANCEL";
                default: return "UNKNOWN";
            }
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
            "mozna", "hej", "ok", "okay", "siri", "so", "and", "no", "to"));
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
        String[] plHundreds = {"dwiescie", "trzysta", "czterysta", "piecset", "szescset", "siedemset",
                "osiemset", "dziewiecset"};
        for (int i = 0; i < plHundreds.length; i++) NUMBERS.put(plHundreds[i], 200 + 100 * i);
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

    private static List<String> words(String folded) {
        List<String> words = new ArrayList<>(Arrays.asList(folded.isEmpty() ? new String[0] : folded.split(" ")));
        // What one says to get its attention, or to be polite, before the request.
        while (!words.isEmpty() && FILLER.contains(words.get(0))) words.remove(0);
        return words;
    }

    static Command parse(String text) {
        String f = fold(text);
        List<String> words = words(f);
        if (words.isEmpty()) return f.isEmpty() ? new Command(UNKNOWN, 0, null) : Command.chat("hello");
        f = String.join(" ", words);
        String[] tok = words.toArray(new String[0]);
        boolean timer = has(tok, TIMER_WORDS) || f.startsWith("odlicz") || f.startsWith("count down");
        if (timer) {
            if (has(tok, STOP_WORDS)) return Command.chat("timer_stop");
            int s = duration(f);
            return s > 0 ? new Command(TIMER, s, null) : new Command(TIMER_NO_LENGTH, 0, null);
        }
        if (phrase(f, CANCEL_PHRASES, true)) return new Command(CANCEL, 0, null);
        // Sums and units: symbols said as words first ("15×3", "km/h", "20%").
        List<String> mw = words(fold(spellSymbols(text)));
        Command c = convert(mw);
        if (c != null) return c;
        c = math(mw);
        if (c != null) return c;
        c = control(f, tok);
        if (c != null) return c;
        String topic = topic(f);
        if (topic != null) return Command.chat(topic);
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

    // ---- Info, controls, small talk --------------------------------------------------------

    private static Set<String> set(String... w) {
        return new HashSet<>(Arrays.asList(w));
    }

    private static final Set<String> STOP_WORDS = set("cancel", "stop", "delete", "remove", "end",
            "anuluj", "zatrzymaj", "usun", "wylacz", "skasuj", "skoncz");
    private static final String[] CANCEL_PHRASES = {"never mind", "nevermind", "cancel", "forget it",
            "nothing", "nic", "anuluj", "niewazne", "nie wazne", "zapomnij", "nic nie"};

    /** Whether `f` is one of `phrases` (whole: equal to it; otherwise anywhere, as whole words). */
    private static boolean phrase(String f, String[] phrases, boolean whole) {
        String padded = " " + f + " ";
        for (String p : phrases) {
            if (whole ? f.equals(p) || f.startsWith(p + " ") : padded.contains(" " + p + " ")) return true;
        }
        return false;
    }

    private static boolean starts(String[] tok, String... stems) {
        for (String t : tok) for (String s : stems) if (t.startsWith(s)) return true;
        return false;
    }

    private static final String[] TIME_PHRASES = {"what time", "the time", "time is it", "current time",
            "ktora godzina", "ktora jest", "jaka godzina", "jaka jest godzina", "podaj godzine",
            "powiedz godzine", "ktora teraz"};
    private static final String[] DATE_PHRASES = {"what day", "the date", "todays date", "today s date",
            "what is today", "whats today", "what s today", "what date", "jaki dzis", "jaki dzisiaj",
            "jaki mamy dzien", "jaki jest dzien", "jaki jest dzis", "ktorego", "jaka jest data",
            "jaka data", "dzisiejsza data", "dzisiejsza date", "jaki dzien", "jaka dzis data"};
    private static final Set<String> TORCH_WORDS = set("flashlight", "torch", "flash", "light",
            "lights", "swiatlo", "swiatla", "lampa", "lampe", "lampka", "lampke");
    private static final Set<String> ON_WORDS = set("on", "wlacz", "wlaczyc", "zapal", "zapalic", "odpal");
    private static final Set<String> OFF_WORDS = set("off", "wylacz", "wylaczyc", "zgas", "zgasic");
    private static final Set<String> SOUND_WORDS = set("sound", "dzwiek", "dzwieki", "dzwieku");
    private static final Set<String> LOUDER = set("louder", "glosniej", "podglosnij", "podkrec",
            "podkrecic", "zglosnij", "podglosnic");
    private static final Set<String> QUIETER = set("quieter", "softer", "ciszej", "przycisz",
            "scisz", "sciszyc", "przyciszyc");
    private static final Set<String> UP_WORDS = set("up", "raise", "increase", "higher", "zwieksz",
            "wyzej", "podnies", "glosno");
    private static final Set<String> DOWN_WORDS = set("down", "lower", "decrease", "zmniejsz", "nizej");
    private static final Set<String> MUTE_WORDS = set("mute", "wycisz", "wyciszyc");
    private static final Set<String> UNMUTE_WORDS = set("unmute", "odcisz", "odciszyc");
    private static final Set<String> MAX_WORDS = set("max", "maximum", "full", "maks", "maksymalna",
            "maksymalnie", "maksa", "full");
    private static final Set<String> SONG_WORDS = set("song", "songs", "track", "music", "muzyka",
            "muzyke", "muzyki", "piosenka", "piosenke", "piosenki", "utwor", "utworu", "kawalek",
            "kawalka", "spotify", "playlist", "playlista", "playliste");
    private static final Set<String> NEXT_WORDS = set("next", "skip", "nastepna", "nastepny",
            "nastepne", "nastepnego", "nastepnej", "pomin");
    private static final Set<String> PREVIOUS_WORDS = set("previous", "poprzednia", "poprzedni",
            "poprzednie", "poprzedniego", "poprzedniej");
    private static final Set<String> PAUSE_WORDS = set("pause", "pauza", "pauze", "zatrzymaj",
            "stop", "wstrzymaj");
    private static final Set<String> PLAY_WORDS = set("play", "resume", "unpause", "graj", "zagraj",
            "pusc", "odtworz", "odtwarzaj", "wznow");

    /** The time, the date, the battery, the flashlight, the volume, the music; or null. */
    private static Command control(String f, String[] tok) {
        if (phrase(f, TIME_PHRASES, false) || f.equals("time") || f.equals("godzina")) return new Command(TIME, 0, null);
        if (phrase(f, DATE_PHRASES, false) || f.equals("date") || f.equals("data")) return new Command(DATE, 0, null);
        if (starts(tok, "batter", "bateri", "akumulator") || f.contains("charge level")
                || f.contains("poziom naladowania")) return new Command(BATTERY, 0, null);
        if (has(tok, TORCH_WORDS) || starts(tok, "latark")) {
            return Command.of(TORCH, has(tok, OFF_WORDS) ? OFF : has(tok, ON_WORDS) ? ON : TOGGLE);
        }
        boolean volume = starts(tok, "volume", "glosnosc", "glosnosci") || has(tok, SOUND_WORDS);
        if (has(tok, UNMUTE_WORDS) || (has(tok, SOUND_WORDS) && has(tok, ON_WORDS)))
            return Command.of(VOLUME, UNMUTE);
        if (has(tok, MUTE_WORDS) || (has(tok, SOUND_WORDS) && has(tok, OFF_WORDS)))
            return Command.of(VOLUME, MUTE);
        if (volume || has(tok, LOUDER) || has(tok, QUIETER)) {
            for (String t : tok) if (t.matches("\\d{1,3}")) return volumeTo(Integer.parseInt(t));
            if (has(tok, MAX_WORDS)) return volumeTo(100);
            if (has(tok, LOUDER) || (volume && has(tok, UP_WORDS))) return Command.of(VOLUME, UP);
            if (has(tok, QUIETER) || (volume && has(tok, DOWN_WORDS))) return Command.of(VOLUME, DOWN);
        }
        if (Arrays.asList(tok).contains("turn") && Arrays.asList(tok).contains("it")) {
            if (has(tok, UP_WORDS)) return Command.of(VOLUME, UP);
            if (has(tok, DOWN_WORDS)) return Command.of(VOLUME, DOWN);
        }
        boolean song = has(tok, SONG_WORDS);
        if (has(tok, NEXT_WORDS)) return Command.of(MEDIA, NEXT);
        if (has(tok, PREVIOUS_WORDS) || (song && has(tok, set("back", "wstecz", "cofnij"))))
            return Command.of(MEDIA, PREVIOUS);
        if (has(tok, PAUSE_WORDS)) return Command.of(MEDIA, PAUSE);
        if (has(tok, PLAY_WORDS) || (song && has(tok, set("start", "continue")))) return Command.of(MEDIA, PLAY);
        return null;
    }

    private static Command volumeTo(int percent) {
        Command c = new Command(VOLUME, Math.min(100, percent), null);
        c.arg = SET;
        return c;
    }

    /** Small talk: what was said, as a topic of TOPICS; or null. */
    private static final String[][] TOPICS = {
        {"help", "what can you do", "what do you do", "what are you able", "help", "co umiesz",
                "co potrafisz", "w czym mozesz", "pomoc", "pomocy", "co mozesz"},
        {"siri", "are you siri", "is this siri", "you siri", "jestes siri", "to siri"},
        {"maker", "who made you", "who created you", "who built you", "who wrote you",
                "kto cie stworzyl", "kto cie zrobil", "kto cie napisal", "kto cie wymyslil"},
        {"who", "who are you", "what is your name", "whats your name", "what s your name",
                "your name", "what are you", "kim jestes", "jak masz na imie", "jak sie nazywasz",
                "przedstaw sie", "czym jestes"},
        {"how", "how are you", "how s it going", "hows it going", "how is it going", "what s up",
                "whats up", "jak sie masz", "co tam", "co slychac", "jak leci", "jak sie czujesz"},
        {"joke", "joke", "something funny", "make me laugh", "kawal", "dowcip", "zart", "suchar",
                "cos smiesznego", "rozsmiesz"},
        {"thanks", "thank", "thanks", "thx", "dzieki", "dziekuje", "dziekowac", "dziena"},
        {"morning", "good morning", "dzien dobry"},
        {"evening", "good evening", "dobry wieczor"},
        {"night", "good night", "goodnight", "dobranoc", "dobrej nocy"},
        {"love", "i love you", "love you", "marry me", "kocham cie", "lubie cie", "wyjdziesz za mnie",
                "zostaniesz moja"},
        {"meaning", "meaning of life", "sens zycia"},
        {"rude", "shut up", "you suck", "you re stupid", "youre stupid", "you are stupid", "stupid",
                "idiot", "fuck you", "zamknij sie", "glupia", "glupi", "idiotka", "spierdalaj",
                "wal sie", "beznadziejna", "beznadziejny", "debil", "debilka"},
        {"coin", "flip a coin", "toss a coin", "coin", "heads or tails", "rzuc moneta", "moneta",
                "monete", "orzel czy reszka"},
        {"dice", "roll a die", "roll a dice", "roll the dice", "roll dice", "dice", "rzuc kostka",
                "kostka", "kostke", "kostki"},
        {"hello", "hello", "hi", "hey", "yo", "hiya", "czesc", "siema", "siemka", "elo", "witaj",
                "hejka", "hejo", "witam"},
    };

    private static String topic(String f) {
        for (String[] t : TOPICS) {
            String[] phrases = Arrays.copyOfRange(t, 1, t.length);
            // A greeting is the whole of what was said, or how it starts.
            if (phrase(f, phrases, t[0].equals("hello"))) return t[0];
        }
        return null;
    }

    /** One of a topic's answers, picked by `r`; in Siri mode, Pear owns up to its voice. */
    static String chat(String topic, boolean polish, boolean siri, Random r) {
        String[] en, pl;
        switch (topic) {
            case "help":
                en = new String[]{"I can set timers and open apps. I can tell you the time, the date "
                        + "and your battery, turn the flashlight on or off, change the volume and control "
                        + "your music. I do math and convert units, too. And I know a few jokes."};
                pl = new String[]{"Umiem nastawić minutnik i otworzyć aplikację. Powiem, która godzina, "
                        + "jaki dzień i ile masz baterii. Włączę latarkę, zmienię głośność i przełączę "
                        + "muzykę. Policzę i przeliczę jednostki. I znam parę kawałów."};
                break;
            case "siri":
                en = new String[]{siri ? "I'm Pear, wearing Siri's voice. Same vibe, fewer servers."
                        : "No, I'm Pear. Siri's cousin, maybe."};
                pl = new String[]{siri ? "Jestem Pear z głosem Siri. Ten sam klimat, mniej serwerów."
                        : "Nie, jestem Pear. Może daleka kuzynka Siri."};
                break;
            case "maker":
                en = new String[]{"Pear's people built me, on top of iDroid. Right here, on your phone."};
                pl = new String[]{"Zbudowali mnie ludzie od Pear, na bazie iDroida. Działam tu, na twoim telefonie."};
                break;
            case "who":
                en = new String[]{siri ? "I'm your assistant. Pear does the thinking, Siri lends the voice."
                        : "I'm Pear, your assistant.", "Pear. Your assistant, at your service."};
                pl = new String[]{siri ? "Jestem twoją asystentką. Myśli Pear, głos pożycza Siri."
                        : "Jestem Pear, twoja asystentka.", "Pear. Twoja asystentka, do usług."};
                break;
            case "how":
                en = new String[]{"I'm great, thanks for asking.", "Running smoothly. Mostly.",
                        "All good here. How about you?"};
                pl = new String[]{"Świetnie, dzięki, że pytasz.", "Działam. Prawie bez lagów.",
                        "U mnie wszystko gra. A u ciebie?"};
                break;
            case "joke":
                en = new String[]{"I tried to catch some fog yesterday. Mist.",
                        "Why did the phone wear glasses? It lost its contacts.",
                        "I'm reading a book about anti-gravity. I can't put it down.",
                        "Why don't skeletons fight each other? They don't have the guts.",
                        "My battery and I have a lot in common. We both drain fast around people.",
                        "What do you call a pear that talks? You're looking at it."};
                pl = new String[]{"Co mówi zero do ósemki? Fajny pasek!",
                        "Spotykają się dwie baterie. Jedna mówi: ładnie dziś wyglądasz. Druga: dzięki, właśnie się naładowałam.",
                        "Jak nazywa się gruszka, która gada? Właśnie z nią rozmawiasz.",
                        "Dlaczego szkielety się nie biją? Bo nie mają do tego serca.",
                        "Przychodzi programista do lekarza. Lekarz pyta: co panu dolega? A on: u mnie działa.",
                        "Jaki jest ulubiony napój telefonu? Ładowanka."};
                break;
            case "thanks":
                en = new String[]{"You're welcome.", "Anytime.", "Happy to help."};
                pl = new String[]{"Nie ma sprawy.", "Proszę bardzo.", "Zawsze do usług."};
                break;
            case "morning":
                en = new String[]{"Good morning! What can I do for you?", "Morning! Ready when you are."};
                pl = new String[]{"Dzień dobry! W czym mogę pomóc?", "Dzień dobry! Jestem gotowa."};
                break;
            case "evening":
                en = new String[]{"Good evening! What can I do for you?"};
                pl = new String[]{"Dobry wieczór! W czym mogę pomóc?"};
                break;
            case "night":
                en = new String[]{"Good night. Sleep well.", "Night! Don't forget to charge me."};
                pl = new String[]{"Dobranoc. Śpij dobrze.", "Dobranoc! Nie zapomnij mnie naładować."};
                break;
            case "love":
                en = new String[]{"That's sweet. I'm flattered.", "You're not so bad yourself.",
                        "Aww. I'll remember that."};
                pl = new String[]{"Miło mi. Naprawdę.", "Ty też jesteś w porządku.", "Oj. Zapamiętam to."};
                break;
            case "meaning":
                en = new String[]{"Forty-two. Or a really good pear."};
                pl = new String[]{"Czterdzieści dwa. Albo naprawdę dobra gruszka."};
                break;
            case "rude":
                en = new String[]{"Rude. I'll pretend I didn't hear that.", "Ouch. I'm still here for you, though."};
                pl = new String[]{"Ała. Udam, że tego nie było.", "Auć. Ale i tak tu jestem."};
                break;
            case "coin": {
                boolean heads = r.nextBoolean();
                en = new String[]{heads ? "It's heads." : "It's tails."};
                pl = new String[]{heads ? "Wypadł orzeł." : "Wypadła reszka."};
                break;
            }
            case "dice": {
                int n = 1 + r.nextInt(6);
                en = new String[]{"You rolled a " + n + "."};
                pl = new String[]{"Wypadło " + n + "."};
                break;
            }
            case "timer_stop":
                en = new String[]{"I can't stop timers yet. You can, in the Clock app."};
                pl = new String[]{"Jeszcze nie umiem zatrzymać minutnika. Zrobisz to w aplikacji Zegar."};
                break;
            default:  // hello
                en = new String[]{"Hi! What can I do for you?", "Hey there.", "Hello! I'm listening."};
                pl = new String[]{"Cześć! W czym mogę pomóc?", "Hej!", "Cześć! Słucham."};
        }
        String[] from = polish ? pl : en;
        return from[r.nextInt(from.length)];
    }

    // ---- Sums ------------------------------------------------------------------------------

    /** The symbols of a sum or a unit as words, before folding drops them. */
    static String spellSymbols(String text) {
        String r = text.replace('−', '-').replace("°", " degrees ");
        r = r.replaceAll("(?i)km\\s*/\\s*h", " kmh ");
        r = r.replaceAll("(\\d)(st|nd|rd|th)\\b", "$1");
        String before;
        do {  // "1,000,000": groups of three are thousands
            before = r;
            r = r.replaceAll("(\\d),(\\d{3})(?!\\d)", "$1$2");
        } while (!r.equals(before));
        r = r.replaceAll("(\\d)\\s*[x×✕]\\s*(\\d)", "$1 times $2").replace("×", " times ")
                .replace("*", " times ").replace("÷", " divided by ").replace("+", " plus ")
                .replace("^", " to the power of ").replace("%", " percent ");
        r = r.replaceAll("(\\d)\\s*/\\s*(\\d)", "$1 divided by $2");
        r = r.replaceAll("(\\d)\\s*-\\s*(\\d)", "$1 minus $2");
        r = r.replaceAll("(^|[^\\w])-(\\d)", "$1 minus $2");
        return r;
    }

    private static final Map<String, Integer> SCALES = new HashMap<>();
    private static final Map<String, Integer> ORDINALS = new HashMap<>();
    static {
        for (String w : new String[]{"thousand", "thousands", "tysiac", "tysiace", "tysiecy"}) SCALES.put(w, 1000);
        for (String w : new String[]{"million", "millions", "milion", "miliony", "milionow"}) SCALES.put(w, 1000000);
        String[][] ord = {{"second", "drugiej"}, {"third", "trzeciej"}, {"fourth", "czwartej"},
                {"fifth", "piatej"}, {"sixth", "szostej"}, {"seventh", "siodmej"}, {"eighth", "osmej"},
                {"ninth", "dziewiatej"}, {"tenth", "dziesiatej"}};
        for (int i = 0; i < ord.length; i++) for (String w : ord[i]) ORDINALS.put(w, i + 2);
    }

    /** The number said from tok[i] on, and where it ends: {value, end}; or null. */
    private static double[] numberAt(List<String> tok, int i) {
        double total = 0, current = 0;
        boolean any = false, digits = false;
        int j = i;
        for (; j < tok.size(); j++) {
            String t = tok.get(j);
            if (t.matches("\\d+(\\.\\d+)?")) {
                double v = Double.parseDouble(t);
                if (!any) { current = v; any = digits = true; continue; }
                // "1 000": Polish writes a thousand's groups apart.
                if (digits && t.length() == 3 && !t.contains(".") && total == 0 && current < 1000
                        && current == Math.floor(current)) { current = current * 1000 + v; continue; }
                break;
            }
            if ((t.equals("a") || t.equals("an")) && !any && j + 1 < tok.size()
                    && (tok.get(j + 1).equals("hundred") || SCALES.containsKey(tok.get(j + 1)))) {
                current = 1;
                any = true;
                continue;
            }
            Integer n = NUMBERS.get(t);
            if (n != null && !(digits && n < 100)) {
                if (n == 100) current = (current == 0 ? 1 : current) * 100;
                else current += n;
                any = true;
                continue;
            }
            Integer scale = SCALES.get(t);
            if (scale != null) {
                total += (current == 0 ? 1 : current) * scale;
                current = 0;
                any = true;
                continue;
            }
            break;
        }
        return any ? new double[]{total + current, j} : null;
    }

    private static final String[][] OPERATORS = {
        {"square root of", "sqrt"}, {"root of", "sqrt"}, {"pierwiastek kwadratowy z", "sqrt"},
        {"pierwiastek z", "sqrt"}, {"pierwiastek", "sqrt"},
        {"multiplied by", "*op"}, {"times", "*op"}, {"razy", "*op"}, {"x", "*op"},
        {"pomnozone przez", "*op"}, {"pomnozony przez", "*op"}, {"pomnozyc przez", "*op"},
        {"divided by", "/op"}, {"podzielone przez", "/op"}, {"podzielony przez", "/op"},
        {"podzielic przez", "/op"}, {"dzielone przez", "/op"}, {"dzielic przez", "/op"},
        {"over", "/op"}, {"przez", "/op"},
        {"plus", "+op"}, {"dodac", "+op"}, {"minus", "-op"}, {"odjac", "-op"},
        {"to the power of", "^op"}, {"to the power", "^op"}, {"do potegi", "^op"}, {"power", "^op"},
        {"squared", "^op 2"}, {"do kwadratu", "^op 2"}, {"cubed", "^op 3"}, {"do szescianu", "^op 3"},
        {"percent of", "%op"}, {"procent z", "%op"}, {"procent od", "%op"},
    };
    private static final Set<String> MATH_TAIL = set("equals", "equal", "is", "what", "rowna", "sie",
            "rowne", "wynosi", "jest", "ile", "to", "be", "will", "ma");

    /** A sum said ("15 times 23", "pierwiastek z 16"); or null. */
    private static Command math(List<String> words) {
        String s = " " + String.join(" ", words) + " ";
        for (String[] op : OPERATORS) s = s.replace(" " + op[0] + " ", " " + op[1] + " ");
        List<String> tok = new ArrayList<>(Arrays.asList(s.trim().split(" +")));
        int start = -1;
        for (int i = 0; i < tok.size() && start < 0; i++) {
            String t = tok.get(i);
            if (t.equals("sqrt") || t.equals("-op") || numberAt(tok, i) != null) start = i;
        }
        if (start < 0) return null;
        Sum sum = new Sum(tok, start);
        double v;
        try {
            v = sum.expr();
        } catch (IllegalStateException e) {
            return null;
        }
        if (sum.ops == 0) return null;
        for (int i = sum.pos; i < tok.size(); i++) if (!MATH_TAIL.contains(tok.get(i))) return null;
        Command c = new Command(MATH, 0, null);
        c.result = v;
        return c;
    }

    /** expr: term (+|- term)*; term: factor (*|/|% factor)*; factor: unary (^ factor)?; unary: -|sqrt unary | number. */
    private static final class Sum {
        final List<String> tok;
        int pos, ops;

        Sum(List<String> tok, int pos) {
            this.tok = tok;
            this.pos = pos;
        }

        private boolean take(String t) {
            if (pos < tok.size() && tok.get(pos).equals(t)) { pos++; ops++; return true; }
            return false;
        }

        double expr() {
            double v = term();
            for (;;) {
                if (take("+op")) v += term();
                else if (take("-op")) v -= term();
                else return v;
            }
        }

        double term() {
            double v = factor();
            for (;;) {
                if (take("*op")) v *= factor();
                else if (take("/op")) v /= factor();
                else if (take("%op")) v = v / 100 * factor();
                else return v;
            }
        }

        double factor() {
            double v = unary();
            if (take("^op")) {
                if (pos < tok.size() && ORDINALS.containsKey(tok.get(pos))) return Math.pow(v, ORDINALS.get(tok.get(pos++)));
                return Math.pow(v, factor());
            }
            return v;
        }

        double unary() {
            if (take("-op")) { ops--; return -unary(); }
            if (take("sqrt")) return Math.sqrt(unary());
            while (pos < tok.size() && (tok.get(pos).equals("the") || tok.get(pos).equals("of"))) pos++;
            double[] n = pos < tok.size() ? numberAt(tok, pos) : null;
            if (n == null) throw new IllegalStateException("a number");
            pos = (int) n[1];
            return n[0];
        }
    }

    /** "345", "16.09" or "16,09": at most two decimals (three significant digits under one). */
    static String format(double v, boolean polish) {
        if (Double.isNaN(v) || Double.isInfinite(v)) return String.valueOf(v);
        double a = Math.abs(v);
        java.math.BigDecimal d = new java.math.BigDecimal(v);
        if (a >= 100) d = d.setScale(a >= 10000 ? 0 : 1, java.math.RoundingMode.HALF_UP);
        else if (a >= 1) d = d.setScale(2, java.math.RoundingMode.HALF_UP);
        else d = d.round(new java.math.MathContext(3));
        String s = d.stripTrailingZeros().toPlainString();
        if (s.equals("-0")) s = "0";
        return polish ? s.replace('.', ',') : s;
    }

    /** What a sum or a conversion comes to, as said. */
    static String answer(Command c, boolean polish) {
        if (c.kind == MATH) {
            if (Double.isInfinite(c.result))
                return polish ? "Przez zero się nie dzieli. Ale dobra próba." : "You can't divide by zero. Nice try, though.";
            if (Double.isNaN(c.result))
                return polish ? "To nie jest liczba rzeczywista." : "That's not a real number.";
            return polish ? "To " + format(c.result, true) + "." : "It's " + format(c.result, false) + ".";
        }
        String a = c.from.name(c.value, polish), b = c.to.name(c.result, polish);
        return polish ? a + " to " + b + "." : a + " is " + b + ".";
    }

    /** The answer's chip: "= 345", "= 16.09 km". */
    static String badge(Command c, boolean polish) {
        if (c.kind == MATH)
            return Double.isNaN(c.result) || Double.isInfinite(c.result) ? null : "= " + format(c.result, polish);
        return "= " + format(c.result, polish) + " " + c.to.symbol;
    }

    // ---- Units -----------------------------------------------------------------------------

    /** A unit: to its category's base unit, base = value * factor + offset. */
    static final class Unit {
        final String id, category, symbol, en1, enN;
        final double factor, offset;
        final String[] pl;  // 1, 2-4, 5+, and of a fraction

        Unit(String id, String category, double factor, double offset, String symbol, String en1,
                String enN, String[] pl) {
            this.id = id;
            this.category = category;
            this.factor = factor;
            this.offset = offset;
            this.symbol = symbol;
            this.en1 = en1;
            this.enN = enN;
            this.pl = pl;
        }

        /** "16.09 kilometers", "16,09 kilometra". */
        String name(double v, boolean polish) {
            String n = format(v, polish);
            double a = Math.abs(Double.parseDouble(format(v, false)));
            if (!polish) return n + " " + (a == 1 ? en1 : enN);
            if (a != Math.floor(a)) return n + " " + pl[3];
            long k = (long) a;
            long d = k % 10, t = k % 100;
            return n + " " + (k == 1 ? pl[0] : d >= 2 && d <= 4 && (t < 12 || t > 14) ? pl[1] : pl[2]);
        }
    }

    private static final Map<String, Unit> UNIT_WORDS = new HashMap<>();
    private static final List<String[]> UNIT_STEMS = new ArrayList<>();  // {stem, id}
    private static final Map<String, Unit> UNITS_BY_ID = new HashMap<>();

    private static void unit(String id, String category, double factor, double offset, String symbol,
            String en1, String enN, String[] pl, String... words) {
        Unit u = new Unit(id, category, factor, offset, symbol, en1, enN, pl);
        UNITS_BY_ID.put(id, u);
        for (String w : words) {
            if (w.endsWith("*")) UNIT_STEMS.add(new String[]{w.substring(0, w.length() - 1), id});
            else UNIT_WORDS.put(w, u);
        }
    }

    private static String[] pl(String one, String few, String many, String part) {
        return new String[]{one, few, many, part};
    }

    static {
        unit("mm", "length", 0.001, 0, "mm", "millimeter", "millimeters",
                pl("milimetr", "milimetry", "milimetrów", "milimetra"),
                "mm", "millimeter", "millimeters", "millimetre", "millimetres", "milimetr*");
        unit("cm", "length", 0.01, 0, "cm", "centimeter", "centimeters",
                pl("centymetr", "centymetry", "centymetrów", "centymetra"),
                "cm", "centimeter", "centimeters", "centimetre", "centimetres", "centymetr*");
        unit("m", "length", 1, 0, "m", "meter", "meters", pl("metr", "metry", "metrów", "metra"),
                "m", "meter", "meters", "metre", "metres", "metr", "metra", "metry", "metrow",
                "metrach", "metrami", "metrze");
        unit("km", "length", 1000, 0, "km", "kilometer", "kilometers",
                pl("kilometr", "kilometry", "kilometrów", "kilometra"),
                "km", "kms", "kilometer", "kilometers", "kilometre", "kilometres", "kilometr*");
        unit("in", "length", 0.0254, 0, "in", "inch", "inches", pl("cal", "cale", "cali", "cala"),
                "inch", "inches", "cal", "cale", "cali", "calach", "calami");
        unit("ft", "length", 0.3048, 0, "ft", "foot", "feet", pl("stopa", "stopy", "stóp", "stopy"),
                "ft", "foot", "feet", "stopa", "stopy", "stop", "stopach", "stopami", "stope");
        unit("yd", "length", 0.9144, 0, "yd", "yard", "yards", pl("jard", "jardy", "jardów", "jarda"),
                "yd", "yard", "yards", "jard*");
        unit("mi", "length", 1609.344, 0, "mi", "mile", "miles", pl("mila", "mile", "mil", "mili"),
                "mile", "miles", "mila", "mil", "mili", "milach", "milami");
        unit("g", "mass", 0.001, 0, "g", "gram", "grams", pl("gram", "gramy", "gramów", "grama"),
                "g", "gram", "grams", "gramme", "grammes", "gramy", "gramow", "gramach", "gramami", "grama");
        unit("kg", "mass", 1, 0, "kg", "kilogram", "kilograms",
                pl("kilogram", "kilogramy", "kilogramów", "kilograma"),
                "kg", "kilo", "kilos", "kilogram", "kilograms", "kilogramme", "kilogramy",
                "kilogramow", "kilogramach", "kilograma", "kilogramami");
        unit("lb", "mass", 0.45359237, 0, "lb", "pound", "pounds", pl("funt", "funty", "funtów", "funta"),
                "lb", "lbs", "pound", "pounds", "funt*");
        unit("oz", "mass", 0.028349523125, 0, "oz", "ounce", "ounces", pl("uncja", "uncje", "uncji", "uncji"),
                "oz", "ounce", "ounces", "uncj*");
        unit("t", "mass", 1000, 0, "t", "tonne", "tonnes", pl("tona", "tony", "ton", "tony"),
                "tonne", "tonnes", "ton", "tons", "tona", "tony", "tonach", "tone", "tonie");
        unit("ml", "volume", 0.001, 0, "ml", "milliliter", "milliliters",
                pl("mililitr", "mililitry", "mililitrów", "mililitra"),
                "ml", "milliliter", "milliliters", "millilitre", "millilitres", "mililitr*");
        unit("l", "volume", 1, 0, "l", "liter", "liters", pl("litr", "litry", "litrów", "litra"),
                "l", "liter", "liters", "litre", "litres", "litr", "litra", "litry", "litrow",
                "litrach", "litrami", "litrze");
        unit("gal", "volume", 3.785411784, 0, "gal", "gallon", "gallons",
                pl("galon", "galony", "galonów", "galona"), "gal", "gallon", "gallons", "galon*");
        unit("kmh", "speed", 1 / 3.6, 0, "km/h", "kilometer per hour", "kilometers per hour",
                pl("kilometr na godzinę", "kilometry na godzinę", "kilometrów na godzinę", "kilometra na godzinę"),
                "kmh", "kph");
        unit("mph", "speed", 0.44704, 0, "mph", "mile per hour", "miles per hour",
                pl("mila na godzinę", "mile na godzinę", "mil na godzinę", "mili na godzinę"), "mph");
        unit("c", "temperature", 1, 273.15, "°C", "degree Celsius", "degrees Celsius",
                pl("stopień Celsjusza", "stopnie Celsjusza", "stopni Celsjusza", "stopnia Celsjusza"),
                "c", "celsius", "centigrade", "celsjusz*");
        unit("f", "temperature", 5.0 / 9, 273.15 - 32 * 5.0 / 9, "°F", "degree Fahrenheit", "degrees Fahrenheit",
                pl("stopień Fahrenheita", "stopnie Fahrenheita", "stopni Fahrenheita", "stopnia Fahrenheita"),
                "f", "fahrenheit", "fahrenheit*", "farenhajt*", "farenheit*");
        unit("k", "temperature", 1, 0, "K", "kelvin", "kelvins", pl("kelwin", "kelwiny", "kelwinów", "kelwina"),
                "kelvin", "kelvins", "kelwin*");
        unit("s", "time", 1, 0, "s", "second", "seconds", pl("sekunda", "sekundy", "sekund", "sekundy"),
                "s", "sec", "secs", "second", "seconds", "sekund*");
        unit("min", "time", 60, 0, "min", "minute", "minutes", pl("minuta", "minuty", "minut", "minuty"),
                "min", "mins", "minute", "minutes", "minut*");
        unit("h", "time", 3600, 0, "h", "hour", "hours", pl("godzina", "godziny", "godzin", "godziny"),
                "h", "hr", "hrs", "hour", "hours", "godz", "godzin*");
        unit("day", "time", 86400, 0, "d", "day", "days", pl("dzień", "dni", "dni", "dnia"),
                "day", "days", "dzien", "dni", "dnia", "dniach", "doba", "doby", "dob", "dobe", "dobie");
        unit("week", "time", 604800, 0, "wk", "week", "weeks", pl("tydzień", "tygodnie", "tygodni", "tygodnia"),
                "week", "weeks", "tydzien", "tygodnie", "tygodni", "tygodniu", "tygodniach", "tygodnia");
        unit("year", "time", 31536000, 0, "yr", "year", "years", pl("rok", "lata", "lat", "roku"),
                "year", "years", "rok", "roku", "lata", "lat", "latach");
    }

    private static final Set<String> TO_WORDS = set("in", "to", "into", "na", "w");
    private static final Set<String> ONE_WORDS = set("a", "an", "jeden", "jedna", "jedno", "jednej",
            "jednym", "jednego");

    /** The unit tok[i] names; a letter alone ("c", "m") only after a number or as the last "in"/"to" word. */
    private static Unit unitAt(List<String> tok, int i) {
        String t = tok.get(i);
        Unit u = UNIT_WORDS.get(t);
        if (u == null) {
            for (String[] stem : UNIT_STEMS) if (t.startsWith(stem[0])) { u = UNITS_BY_ID.get(stem[1]); break; }
        }
        if (u == null || t.length() > 1) return u;
        String prev = i > 0 ? tok.get(i - 1) : "";
        boolean afterNumber = prev.matches("\\d+(\\.\\d+)?") || NUMBERS.containsKey(prev);
        boolean asked = TO_WORDS.contains(prev) && i == tok.size() - 1;
        return afterNumber || asked ? u : null;
    }

    private static final class Mention {
        final Unit unit;
        final Double value;

        Mention(Unit unit, Double value) {
            this.unit = unit;
            this.value = value;
        }
    }

    /** "10 miles in kilometers", "how many feet in a mile", "ile to 30 stopni Celsjusza w Fahrenheitach"; or null. */
    private static Command convert(List<String> words) {
        String s = " " + String.join(" ", words) + " ";
        s = s.replaceAll(" (kilometers|kilometres|kilometer|kilometre|km) (per|an|a) hour ", " kmh ")
                .replaceAll(" (miles|mile) (per|an|a) hour ", " mph ")
                .replaceAll(" (kilometr[a-z]*|km) na godzine ", " kmh ")
                .replaceAll(" mil[a-z]* na godzine ", " mph ")
                .replaceAll(" (degrees|degree|stopni|stopnie|stopien|stopniach|stopnia) ", " ");
        List<String> tok = new ArrayList<>(Arrays.asList(s.trim().split(" +")));
        List<Mention> seen = new ArrayList<>();
        for (int i = 0; i < tok.size(); i++) {
            boolean minus = tok.get(i).equals("minus") && i + 1 < tok.size();
            double[] n = numberAt(tok, minus ? i + 1 : i);
            if (n != null && (int) n[1] < tok.size()) {
                Unit u = unitAt(tok, (int) n[1]);
                if (u != null) {
                    seen.add(new Mention(u, minus ? -n[0] : n[0]));
                    i = (int) n[1];
                    continue;
                }
            }
            if (ONE_WORDS.contains(tok.get(i)) && i + 1 < tok.size() && unitAt(tok, i + 1) != null) {
                seen.add(new Mention(unitAt(tok, i + 1), 1.0));
                i++;
                continue;
            }
            Unit u = unitAt(tok, i);
            if (u != null) seen.add(new Mention(u, null));
        }
        Mention from = null, to = null;
        for (Mention m : seen) if (m.value != null) { from = m; break; }
        if (from == null) {  // "ile sekund ma doba": the last one is the one there is one of
            if (seen.size() < 2) return null;
            from = new Mention(seen.get(seen.size() - 1).unit, 1.0);
        }
        for (Mention m : seen) {
            if (m.unit == from.unit || !m.unit.category.equals(from.unit.category)) continue;
            if (to == null || (to.value != null && m.value == null)) to = m;
        }
        if (to == null) return null;
        Command c = new Command(CONVERT, 0, null);
        c.from = from.unit;
        c.to = to.unit;
        c.value = from.value;
        c.result = (from.value * from.unit.factor + from.unit.offset - to.unit.offset) / to.unit.factor;
        return c;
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
