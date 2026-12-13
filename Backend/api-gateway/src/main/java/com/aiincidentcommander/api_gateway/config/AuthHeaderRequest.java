package com.aiincidentcommander.api_gateway.config;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletRequestWrapper;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Enumeration;
import java.util.List;


public class AuthHeaderRequest extends HttpServletRequestWrapper {

    public static final String USER_HEADER = "X-Auth-User";

    private final String username; // null when nobody is logged in

    public AuthHeaderRequest(HttpServletRequest request, String username) {
        super(request);
        this.username = username;
    }

    @Override
    public String getHeader(String name) {
        if (USER_HEADER.equalsIgnoreCase(name)) {
            return username;
        }
        return super.getHeader(name);
    }

    @Override
    public Enumeration<String> getHeaders(String name) {
        if (USER_HEADER.equalsIgnoreCase(name)) {
            return username == null
                    ? Collections.emptyEnumeration()
                    : Collections.enumeration(List.of(username));
        }
        return super.getHeaders(name);
    }

    @Override
    public Enumeration<String> getHeaderNames() {
        List<String> names = new ArrayList<>();
        Enumeration<String> original = super.getHeaderNames();
        while (original.hasMoreElements()) {
            String n = original.nextElement();
            if (!USER_HEADER.equalsIgnoreCase(n)) {
                names.add(n);
            }
        }
        if (username != null) {
            names.add(USER_HEADER);
        }
        return Collections.enumeration(names);
    }
}