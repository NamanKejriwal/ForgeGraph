package demo.extra;

/** Independent of the other targets, so editing core never rebuilds it. */
public final class Greeting {

    private Greeting() {
    }

    public static String hello(String name) {
        return "Hello, " + name;
    }
}
