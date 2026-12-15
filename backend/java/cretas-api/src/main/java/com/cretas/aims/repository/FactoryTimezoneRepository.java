package com.cretas.aims.repository;

import com.cretas.aims.entity.FactorySettings;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.Repository;
import org.springframework.data.repository.query.Param;

import java.util.Optional;

/** Business-day calculation only. No entity reads or inherited CRUD methods. */
public interface FactoryTimezoneRepository extends Repository<FactorySettings, Integer> {
    @Query("select s.timezone from FactorySettings s where s.factoryId = :factoryId")
    Optional<String> findTimezoneByFactoryId(@Param("factoryId") String factoryId);
}
