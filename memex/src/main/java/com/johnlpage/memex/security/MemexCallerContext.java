package com.johnlpage.memex.security;

/** Identity and demo role resolved for the current HTTP request. */
public record MemexCallerContext(MemexRole role, String actingUser) {}
