package com.paylab.core.util;

public final class Luhn {
    private Luhn() {}
    public static boolean valid(String pan) {
        if (pan == null || !pan.matches("\\d{12,19}")) return false;
        int sum = 0; boolean dbl = false;
        for (int i = pan.length() - 1; i >= 0; i--) {
            int d = pan.charAt(i) - '0';
            if (dbl) { d *= 2; if (d > 9) d -= 9; }
            sum += d; dbl = !dbl;
        }
        return sum % 10 == 0;
    }
    public static String brand(String pan) {
        if (pan.startsWith("4")) return "visa";
        if (pan.matches("^(5[1-5]|2[2-7]).*")) return "mastercard";
        if (pan.matches("^3[47].*")) return "amex";
        return "unknown";
    }
}
