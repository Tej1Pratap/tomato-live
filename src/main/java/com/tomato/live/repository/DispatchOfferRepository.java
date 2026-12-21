package com.tomato.live.repository;

import com.tomato.live.domain.DispatchOfferEntity;
import com.tomato.live.domain.OfferStatus;
import jakarta.persistence.LockModeType;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.time.Instant;
import java.util.List;
import java.util.Optional;

public interface DispatchOfferRepository extends JpaRepository<DispatchOfferEntity, String> {

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("SELECT o FROM DispatchOfferEntity o WHERE o.offerId = :offerId")
    Optional<DispatchOfferEntity> findByIdForUpdate(@Param("offerId") String offerId);

    @Query("SELECT o FROM DispatchOfferEntity o WHERE o.riderId = :riderId AND o.status = :status AND o.expiresAt > :now ORDER BY o.createdAt ASC")
    List<DispatchOfferEntity> findActiveOffersForRider(@Param("riderId") String riderId,
                                                       @Param("status") OfferStatus status,
                                                       @Param("now") Instant now);

    @Query("SELECT o FROM DispatchOfferEntity o WHERE o.orderId = :orderId AND o.status = :status")
    Optional<DispatchOfferEntity> findActiveOfferForOrder(@Param("orderId") String orderId,
                                                          @Param("status") OfferStatus status);

    List<DispatchOfferEntity> findByStatusAndExpiresAtLessThanEqual(OfferStatus status, Instant now);

    List<DispatchOfferEntity> findByOrderIdOrderByCreatedAtAsc(String orderId);

    @Query("SELECT DISTINCT o.riderId FROM DispatchOfferEntity o WHERE o.orderId = :orderId")
    List<String> findTriedRiderIds(@Param("orderId") String orderId);

    @Query("SELECT o.riderId FROM DispatchOfferEntity o WHERE o.status = :status AND o.expiresAt > :now")
    List<String> findRiderIdsWithPendingOffer(@Param("status") OfferStatus status, @Param("now") Instant now);

    long countByStatus(OfferStatus status);
}
