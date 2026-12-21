package com.tomato.live.repository;

import com.tomato.live.domain.ActorEntity;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.Optional;

public interface ActorRepository extends JpaRepository<ActorEntity, String> {
    Optional<ActorEntity> findByEmail(String email);
    boolean existsByEmail(String email);
}
