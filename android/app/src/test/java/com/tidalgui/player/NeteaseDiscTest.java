package com.tidalgui.player;

import static org.junit.Assert.assertEquals;

import org.junit.Test;

public class NeteaseDiscTest {
    @Test
    public void readsDiscNumberFromCdField() {
        assertEquals(1, NeteaseClient.discNumber("01"));
        assertEquals(2, NeteaseClient.discNumber("2"));
        assertEquals(3, NeteaseClient.discNumber("CD3"));
        assertEquals(0, NeteaseClient.discNumber(""));
        assertEquals(0, NeteaseClient.discNumber(null));
        assertEquals(0, NeteaseClient.discNumber("20240101"));
    }
}
