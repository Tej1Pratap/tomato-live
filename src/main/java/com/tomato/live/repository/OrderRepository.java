package com.tomato.live.repository;

import com.tomato.live.domain.DispatchStatus;
import com.tomato.live.domain.OrderEntity;
import com.tomato.live.domain.OrderStatus;
import jakarta.persistence.LockModeType;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.time.Instant;
import java.util.List;
import java.util.Optional;

public interface OrderRepository extends JpaRepository<OrderEntity, String> {

    Optional<OrderEntity> findByCustomerIdAndIdempotencyKey(String customerId, String idempotencyKey);

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("SELECT o FROM OrderEntity o WHERE o.id = :id")
    Optional<OrderEntity> findByIdForUpdate(@Param("id") String id);

    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Query("UPDATE OrderEntity o SET o.riderId = :riderId, o.dispatchStatus = :dispatchStatus, " +
           "o.assignedAt = :now, o.updatedAt = :now " +
           "WHERE o.id = :orderId AND o.status = :expectedStatus AND o.riderId IS NULL")
    int tryAssignRider(@Param("orderId") String orderId,
                       @Param("riderId") String riderId,
                       @Param("expectedStatus") OrderStatus expectedStatus,
                       @Param("dispatchStatus") DispatchStatus dispatchStatus,
                       @Param("now") Instant now);

    List<OrderEntity> findByStatusAndRiderIdIsNull(OrderStatus status);

    List<OrderEntity> findByRiderIdAndStatusIn(String riderId, List<OrderStatus> statuses);

    List<OrderEntity> findByCustomerIdOrderByCreatedAtDesc(String customerId);

    List<OrderEntity> findByRestaurantIdOrderByCreatedAtDesc(String restaurantId);

    List<OrderEntity> findByRiderIdOrderByCreatedAtDesc(String riderId);

    List<OrderEntity> findByStatusIn(List<OrderStatus> statuses);

    long countByStatusAndRiderIdIsNull(OrderStatus status);
    long countByStatus(OrderStatus status);
}
