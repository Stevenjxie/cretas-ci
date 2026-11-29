package com.cretas.aims.repository;

import com.cretas.aims.entity.User;
import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;

class UserAdministrationRepositoryImpl implements UserAdministrationRepository {
    @PersistenceContext
    private EntityManager entityManager;

    @Override
    public void refreshForAdministration(User user) {
        entityManager.refresh(user);
    }
}
