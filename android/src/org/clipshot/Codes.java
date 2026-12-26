package org.clipshot;

import java.util.Locale;

/** The pairing code as people type it. */
final class Codes {
    static final int LENGTH = 12;

    static String plain(String typed) { return typed.toUpperCase(Locale.ROOT).replaceAll("[^A-Z0-9]", ""); }

    static boolean complete(String typed) { return plain(typed).length() == LENGTH; }

    /** ABCD-EFGH-2345, however it was typed. Nothing beyond the code's length is kept. */
    static String format(String typed) {
        String s = plain(typed);
        if (s.length() > LENGTH) s = s.substring(0, LENGTH);
        StringBuilder nice = new StringBuilder();
        for (int i = 0; i < s.length(); i++) {
            if (i > 0 && i % 4 == 0) nice.append('-');
            nice.append(s.charAt(i));
        }
        return nice.toString();
    }
}
