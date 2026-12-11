package com.gatar.recipedealer.web;

import org.springframework.stereotype.Controller;
import org.springframework.web.bind.annotation.GetMapping;

/**
 * Pages the backend serves on the website's host (Caddy routes them to the app): {@code /j} for a scanned pairing QR
 * and {@code /revert} for the "To nie ja" link (docs/accounts-simplification.md §5, §7). Both read their code or token
 * from the URL fragment with a script ({@code static/pages/}); CSP without inline scripts ({@code SecurityConfig}).
 */
@Controller
public class PageController {

    @GetMapping("/j")
    public String join() {
        return "forward:/pages/j.html";
    }

    @GetMapping("/revert")
    public String revert() {
        return "forward:/pages/revert.html";
    }

    /** "Delete my household" (stage 8): the form for the address, or with {@code #token} the confirmation. */
    @GetMapping("/delete")
    public String delete() {
        return "forward:/pages/delete.html";
    }
}
