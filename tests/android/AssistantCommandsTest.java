// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel;

import java.util.Arrays;
import java.util.List;

// javac -d /tmp/t app/src/dev/idroid/panel/AssistantCommands.java tests/android/AssistantCommandsTest.java
// java -cp /tmp/t dev.idroid.panel.AssistantCommandsTest
public class AssistantCommandsTest {
    static int failures;

    static void check(String said, String want) {
        String got = AssistantCommands.parse(said).toString();
        if (!got.equals(want)) {
            failures++;
            System.out.println("FAIL \"" + said + "\": " + got + ", want " + want);
        }
    }

    static void app(String heard, List<AssistantCommands.App> apps, String want) {
        AssistantCommands.App a = AssistantCommands.findApp(heard, apps);
        String got = a == null ? null : a.bundle;
        if (want == null ? got != null : !want.equals(got)) {
            failures++;
            System.out.println("FAIL app \"" + heard + "\": " + got + ", want " + want);
        }
    }

    public static void main(String[] args) {
        // What Google's on-device recognizer wrote for Piper's "set a timer for one minute".
        check("Set a timer for one minute", "TIMER 60");
        check("set a timer for 5 minutes", "TIMER 300");
        check("Set a 10 minute timer", "TIMER 600");
        check("timer for 90 seconds", "TIMER 90");
        check("start a timer for an hour and a half", "TIMER 5400");
        check("set a timer for half an hour", "TIMER 1800");
        check("set a timer for one and a half minutes", "TIMER 90");
        check("set a timer for 1 hour 30 minutes", "TIMER 5400");
        check("set a timer for 2 minutes and 30 seconds", "TIMER 150");
        check("set a timer for twenty five minutes", "TIMER 1500");
        check("a timer for 10", "TIMER 600");
        check("timer 1:30", "TIMER 90");
        check("Hey Pear, set a timer for a minute please", "TIMER 60");
        check("set a timer", "TIMER ?");
        check("Ustaw minutnik na minutę", "TIMER 60");
        check("ustaw minutnik na 5 minut", "TIMER 300");
        check("nastaw timer na dwie minuty", "TIMER 120");
        check("minutnik na pół godziny", "TIMER 1800");
        check("ustaw minutnik na półtorej minuty", "TIMER 90");
        check("ustaw minutnik na godzinę i pół", "TIMER 5400");
        check("odlicz 30 sekund", "TIMER 30");
        check("nastaw stoper na kwadrans", "TIMER 900");
        check("ustaw minutnik na 2,5 minuty", "TIMER 150");
        check("ustaw minutnik", "TIMER ?");
        check("open Calculator", "OPEN calculator");
        check("Open the Settings app", "OPEN settings");
        check("launch app store", "OPEN app store");
        check("start Discord", "OPEN discord");
        check("Otwórz kalkulator", "OPEN kalkulator");
        check("otwórz aplikację Pogoda", "OPEN pogoda");
        check("Uruchom ustawienia proszę", "OPEN ustawienia");
        check("what's the weather", "UNKNOWN");
        check("open", "UNKNOWN");
        check("", "UNKNOWN");

        List<AssistantCommands.App> installed = Arrays.asList(
                new AssistantCommands.App("com.apple.calculator", "Calculator"),
                new AssistantCommands.App("com.apple.Preferences", "Settings"),
                new AssistantCommands.App("com.apple.weather", "Weather"),
                new AssistantCommands.App("com.apple.AppStore", "App Store"),
                new AssistantCommands.App("dev.pear.android.com.discord", "Discord"),
                new AssistantCommands.App("com.apple.mobilenotes", "Notes"),
                new AssistantCommands.App("com.apple.VoiceMemos", "Voice Memos"));
        app("calculator", installed, "com.apple.calculator");
        app("kalkulator", installed, "com.apple.calculator");
        app("pogode", installed, "com.apple.weather");
        app("appstore", installed, "com.apple.AppStore");
        app("discord", installed, "dev.pear.android.com.discord");
        app("notes", installed, "com.apple.mobilenotes");
        app("voice memo", installed, "com.apple.VoiceMemos");
        app("dyktafon", installed, "com.apple.VoiceMemos");
        app("spotify", installed, null);
        app("maps", installed, null);  // listed by iOS, not installed: not opened
        app("maps", Arrays.<AssistantCommands.App>asList(), "com.apple.Maps");  // no list: iOS's own

        if (!AssistantCommands.length(90, false).equals("1 minute and 30 seconds")) throw new AssertionError();
        if (!AssistantCommands.length(60, true).equals("1 minutę")) throw new AssertionError();
        if (!AssistantCommands.length(300, true).equals("5 minut")) throw new AssertionError();
        if (!AssistantCommands.length(1320, true).equals("22 minuty")) throw new AssertionError();
        if (!AssistantCommands.length(720, true).equals("12 minut")) throw new AssertionError();
        if (!AssistantCommands.clock(5400).equals("1:30:00")) throw new AssertionError();
        // The time, the date, the battery; the flashlight, the volume, the music.
        check("Hey Siri what's the time", "TIME");
        check("Która godzina?", "TIME");
        check("jaki dziś dzień", "DATE");
        check("how much battery do I have", "BATTERY");
        check("ile mam baterii", "BATTERY");
        check("turn on the flashlight", "TORCH on");
        check("wyłącz latarkę", "TORCH off");
        check("flashlight", "TORCH toggle");
        check("louder", "VOLUME up");
        check("przycisz", "VOLUME down");
        check("set the volume to 50%", "VOLUME 50%");
        check("głośność na 30", "VOLUME 30%");
        check("wycisz", "VOLUME mute");
        check("następna piosenka", "MEDIA next");
        check("previous track", "MEDIA previous");
        check("pauza", "MEDIA pause");
        check("puść muzykę", "MEDIA play");
        // Sums and units.
        check("what's 15 times 23", "MATH 345");
        check("15 × 23", "MATH 345");
        check("ile to jest 15 razy 23", "MATH 345");
        check("what is 100 divided by 7", "MATH 14.29");
        check("pierwiastek z 144", "MATH 12");
        check("20% of 150", "MATH 30");
        check("dwa plus dwa", "MATH 4");
        check("one hundred twenty three plus 7", "MATH 130");
        check("1,000 times 3", "MATH 3000");
        check("2,5 razy 4", "MATH 10");
        check("10 do potęgi trzeciej", "MATH 1000");
        check("10 minus 15", "MATH -5");
        check("convert 10 miles to kilometers", "CONVERT 10 mi km 16.09");
        check("how many feet in a mile", "CONVERT 1 mi ft 5280");
        check("ile stóp ma mila", "CONVERT 1 mi ft 5280");
        check("30 stopni Celsjusza w Fahrenheitach", "CONVERT 30 c f 86");
        check("what's 30 C in F", "CONVERT 30 c f 86");
        check("minus 40 celsius in fahrenheit", "CONVERT -40 c f -40");
        check("ile sekund ma doba", "CONVERT 1 day s 86400");
        check("100 km/h in mph", "CONVERT 100 kmh mph 62.14");
        AssistantCommands.Command miles = AssistantCommands.parse("ile to 10 mil w kilometrach");
        if (!AssistantCommands.answer(miles, true).equals("10 mil to 16,09 kilometra.")) throw new AssertionError(AssistantCommands.answer(miles, true));
        if (!AssistantCommands.answer(miles, false).equals("10 miles is 16.09 kilometers.")) throw new AssertionError();
        if (!AssistantCommands.answer(AssistantCommands.parse("7 / 0"), false).startsWith("You can't divide by zero")) throw new AssertionError();
        // Small talk, and never mind.
        check("tell me a joke", "CHAT joke");
        check("kim jesteś", "CHAT who");
        check("are you siri", "CHAT siri");
        check("dzięki", "CHAT thanks");
        check("dobranoc", "CHAT night");
        check("hey", "CHAT hello");
        check("co umiesz", "CHAT help");
        check("rzuć monetą", "CHAT coin");
        check("cancel the timer", "CHAT timer_stop");
        check("never mind", "CANCEL");
        check("what's the weather", "UNKNOWN");
        if (failures > 0) throw new AssertionError(failures + " failed");
        System.out.println("AssistantCommands OK");
    }
}
