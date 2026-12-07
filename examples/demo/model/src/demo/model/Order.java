package demo.model;

import demo.core.Money;
import java.util.List;

/** An order: a customer and the prices of the items they bought. */
public record Order(String customer, List<Money> items) {

    public Money total() {
        Money total = new Money(0);
        for (Money item : items) {
            total = total.plus(item);
        }
        return total;
    }
}
