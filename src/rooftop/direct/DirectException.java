package rooftop.direct;

/** Rooftop Direct could not start. The message is for the user: what went wrong; {@link #advice()} says what to do. */
public class DirectException extends Exception {
    private static final long serialVersionUID = 1L;
    private final String advice;

    public DirectException(String reason, String advice) {
        super(reason);
        this.advice = advice;
    }

    public String advice() {
        return advice;
    }
}
