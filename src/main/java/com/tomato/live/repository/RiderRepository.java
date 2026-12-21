package com.tomato.live.repository;

import com.tomato.live.domain.RiderEntity;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.time.Instant;
import java.util.Collection;
import java.util.List;

public interface RiderRepository extends JpaRepository<RiderEntity, String> {

    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Query("UPDATE RiderEntity r SET r.activeOrderCount = r.activeOrderCount + 1, r.updatedAt = :now " +
           "WHERE r.id = :riderId AND r.activeOrderCount < r.capacity")
    int tryIncrementActiveOrders(@Param("riderId") String riderId, @Param("now") Instant now);

    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Query("UPDATE RiderEntity r SET r.activeOrderCount = CASE WHEN r.activeOrderCount > 0 THEN r.activeOrderCount - 1 ELSE 0 END, " +
           "r.updatedAt = :now WHERE r.id = :riderId")
    int decrementActiveOrders(@Param("riderId") String riderId, @Param("now") Instant now);

    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Query("UPDATE RiderEntity r SET r.online = false, r.updatedAt = :now " +
           "WHERE r.online = true AND (r.lastSeenAt IS NULL OR r.lastSeenAt < :cutoff)")
    int markStaleRidersOffline(@Param("cutoff") Instant cutoff, @Param("now") Instant now);

    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Query("UPDATE RiderEntity r SET r.online = true, r.lastLat = :lat, r.lastLng = :lng, " +
           "r.heading = :heading, r.speedKmh = :speedKmh, r.lastSeenAt = :seenAt, r.updatedAt = :now " +
           "WHERE r.id = :riderId")
    int updateLocation(@Param("riderId") String riderId,
                       @Param("lat") double lat,
                       @Param("lng") double lng,
                       @Param("heading") Double heading,
                       @Param("speedKmh") Double speedKmh,
                       @Param("seenAt") Instant seenAt,
                       @Param("now") Instant now);

    List<RiderEntity> findByIdIn(Collection<String> ids);
    long countByOnlineTrue();
}
