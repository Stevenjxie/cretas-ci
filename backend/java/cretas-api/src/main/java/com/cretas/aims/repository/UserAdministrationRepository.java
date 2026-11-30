package com.cretas.aims.repository;

import com.cretas.aims.entity.User;

public interface UserAdministrationRepository {
    /** Re-read the target after taking the factory account-management lock. */
    void refreshForAdministration(User user);
}
