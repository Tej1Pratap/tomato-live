package com.tomato.live.repository;

import com.tomato.live.domain.PaymentEventEntity;
import org.springframework.data.jpa.repository.JpaRepository;

public interface PaymentEventRepository extends JpaRepository<PaymentEventEntity, String> {
}
