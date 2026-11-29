package com.cretas.aims.repository;

/** Scalar authorization fields, independent of the request's managed User entities. */
public record UserAuthorizationState(String roleCode, Boolean active) {
}
