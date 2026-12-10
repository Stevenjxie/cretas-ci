package com.cretas.aims.utils;

import com.cretas.aims.entity.User;
import com.cretas.aims.repository.UserRepository;

public final class FactoryUserNames {
    private FactoryUserNames() {}

    public static String findFullName(UserRepository users, String factoryId, Long userId) {
        return userId == null ? null : users.findByIdAndFactoryId(userId, factoryId)
                .map(FactoryUserNames::fullName)
                .orElse(null);
    }

    public static String fullName(User user) {
        String name = user.getFullName();
        return name == null || name.isBlank() ? null : name.strip();
    }
}
