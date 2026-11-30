package com.tidalgui.player;

import java.util.ArrayDeque;

/** History within the active bottom navigation destination. */
final class PageHistory {
    private final ArrayDeque<Page> parents = new ArrayDeque<>();

    static boolean isDestination(Page page, boolean pureLocal) {
        return page == Page.HOME || page == Page.LOCAL || page == Page.CLASSICAL || page == Page.SEARCH
                || page == (pureLocal ? Page.SETTINGS : Page.SOURCES);
    }

    void clear() {
        parents.clear();
    }

    void visit(Page from, Page to, boolean pureLocal) {
        if (isDestination(to, pureLocal)) {
            clear();
        } else {
            visitDetail(from, to);
        }
    }

    void visitDetail(Page from, Page to) {
        if (from != to) {
            // Reopening a parent (e.g. player → queue → player) should unwind to it.
            if (parents.contains(to)) {
                while (!hasParent(to)) parents.pop();
                parents.pop();
            } else {
                parents.push(from);
            }
        }
    }

    boolean hasParent(Page page) {
        return parents.peek() == page;
    }

    Page back() {
        return backTo(Page.HOME);
    }

    Page backTo(Page fallback) {
        return parents.isEmpty() ? fallback : parents.pop();
    }

    Page destination(Page current, boolean pureLocal) {
        Page first = parents.peekLast();
        if (isDestination(first, pureLocal)) return first;
        return isDestination(current, pureLocal) ? current : Page.HOME;
    }
}
