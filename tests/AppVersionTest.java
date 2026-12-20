package io.maurizio.hyperdesktop;

/**
 * Test JVM standalone per {@code AppVersion} (confronto dei tag delle release).
 * Exit code 0 = tutte le asserzioni passate, 1 = fallimento.
 */
public final class AppVersionTest {

    private static int checks, failures;

    public static void main(String[] args) {
        newer("1.14.1", "1.14.0");
        newer("v1.14.1", "1.14.0");
        newer("v1.15.0", "1.14.9");
        newer("v2.0.0", "1.99.99");
        newer("v1.14.10", "1.14.9");          // numerico, non alfabetico
        newer("v1.14.1", "1.14");
        same("v1.14.0", "1.14.0");
        same("1.14", "1.14.0");
        same("V1.14.0", "v1.14.0");
        // build di test
        newer("v1.14.1-test1", "1.14.0");
        newer("v1.14.0", "v1.14.0-test11");   // la stabile vince sulle sue test
        newer("v1.14.0-test11", "v1.14.0-test9");
        newer("v1.14.0-test2", "v1.14.0-test1");
        same("v1.14.0-test3", "v1.14.0-test3");
        older("v1.14.0-test11", "1.14.0");
        older("v1.13.0", "1.14.0-test1");
        // pre-release
        check(AppVersion.isPreRelease("v1.14.1-test1"), "isPreRelease test1");
        check(!AppVersion.isPreRelease("v1.14.1"), "isPreRelease stable");
        check(!AppVersion.isPreRelease("1.14.1"), "isPreRelease plain");
        // input strani: niente eccezioni
        AppVersion.compare(null, "1.0");
        AppVersion.compare("", "");
        AppVersion.compare("vX", "1.0");
        AppVersion.compare("v1..2-", "1.2");

        System.out.println(checks + " checks, " + failures + " failures");
        System.exit(failures == 0 ? 0 : 1);
    }

    private static void newer(String a, String b) {
        check(AppVersion.compare(a, b) > 0, a + " > " + b);
        check(AppVersion.compare(b, a) < 0, b + " < " + a);
        check(AppVersion.isNewer(a, b), "isNewer " + a + " " + b);
    }

    private static void older(String a, String b) { newer(b, a); }

    private static void same(String a, String b) {
        check(AppVersion.compare(a, b) == 0, a + " == " + b);
        check(!AppVersion.isNewer(a, b), "!isNewer " + a + " " + b);
    }

    private static void check(boolean ok, String what) {
        checks++;
        if (!ok) { failures++; System.out.println("FAIL: " + what); }
    }
}
