package com.tomato.live.repository;

import com.tomato.live.domain.RiderLocationHistoryEntity;
import org.springframework.data.jpa.repository.JpaRepository;

public interface RiderLocationHistoryRepository extends JpaRepository<RiderLocationHistoryEntity, Long> {
}
