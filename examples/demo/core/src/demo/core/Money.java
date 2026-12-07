package demo.core;

/** An amount of money in cents, so sums never round. */
public record Money(long cents) {

    public Money plus(Money other) {
        return new Money(cents + other.cents);
    }

    @Override
    public String toString() {
        return String.format("%d.%02d", cents / 100, cents % 100);
    }
}
