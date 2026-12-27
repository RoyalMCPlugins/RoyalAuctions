package com.mystipixel.royalauctions.gui;

import com.mystipixel.royalauctions.category.Category;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;

class CategoryButtonsTest {

    private static Category category(String id) {
        return new Category(id, id, null, 0, null);
    }

    @Test
    void categoriesPastTheLastSlotHaveNoButton() {
        Category a = category("a"), b = category("b"), c = category("c");
        assertEquals(List.of(), BrowseGui.withoutButton(List.of(a, b), 6));
        assertEquals(List.of(), BrowseGui.withoutButton(List.of(a, b), 2));
        assertEquals(List.of(c), BrowseGui.withoutButton(List.of(a, b, c), 2));
        assertEquals(List.of(a, b), BrowseGui.withoutButton(List.of(a, b), 0));
    }
}
