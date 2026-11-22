package com.ticketing.auth.domain.repository;

import com.ticketing.auth.domain.model.User;
import jakarta.persistence.LockModeType;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;

import java.util.Optional;

@Repository
public interface UserRepository extends JpaRepository<User, String> {

    // All read queries annotated @Transactional(readOnly=true) →
    // DataSourceConfig.RoutingDataSource routes them to the slave.

    @Transactional(readOnly = true)
    Optional<User> findByEmail(String email);

    @Transactional(readOnly = true)
    Optional<User> findByUsername(String username);

    @Transactional(readOnly = true)
    boolean existsByEmail(String email);

    @Transactional(readOnly = true)
    boolean existsByUsername(String username);

    @Transactional(readOnly = true)
    @Query("SELECT u FROM User u WHERE u.id = :id AND u.enabled = true")
    Optional<User> findActiveById(String id);

    /**
     * SELECT ... FOR UPDATE on the user row. Refresh, logout and logout-all take
     * this lock before reading or changing any of the user's refresh tokens, so
     * for one user they run one at a time. Not read-only: a lock must be taken
     * on the master, and the caller's write transaction already routes there.
     */
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("SELECT u FROM User u WHERE u.id = :id")
    Optional<User> lockById(String id);
}
