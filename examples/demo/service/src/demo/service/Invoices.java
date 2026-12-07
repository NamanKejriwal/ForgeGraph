package demo.service;

import demo.model.Order;

/** Turns an order into the one line printed on an invoice. */
public final class Invoices {

    private Invoices() {
    }

    public static String line(Order order) {
        return order.customer() + ": " + order.items().size() + " items, total " + order.total();
    }
}
