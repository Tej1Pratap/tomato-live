package com.tomato.live.service;

import com.tomato.live.config.AppProperties;
import com.tomato.live.domain.ActorEntity;
import com.tomato.live.domain.RiderEntity;
import com.tomato.live.error.ApiException;
import com.tomato.live.repository.ActorRepository;
import com.tomato.live.repository.RiderRepository;
import com.tomato.live.security.JwtService;
import com.tomato.live.security.Role;
import com.tomato.live.web.dto.Dtos;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

@Service
public class EvalActorService {
    private final AppProperties properties;
    private final ActorRepository actorRepository;
    private final RiderRepository riderRepository;
    private final JwtService jwtService;
    private final LocationStore locationStore;

    public EvalActorService(AppProperties properties,
                            ActorRepository actorRepository,
                            RiderRepository riderRepository,
                            JwtService jwtService,
                            LocationStore locationStore) {
        this.properties = properties;
        this.actorRepository = actorRepository;
        this.riderRepository = riderRepository;
        this.jwtService = jwtService;
        this.locationStore = locationStore;
    }

    @Transactional
    public Dtos.EvalActorsResponse createActors(Dtos.EvalActorsRequest req) {
        if (!properties.enableEvalHooks()) {
            throw new ApiException(HttpStatus.NOT_FOUND, "NOT_FOUND", "Eval hooks are disabled");
        }

        double baseLat = req.near() != null ? req.near().lat() : 12.9716;
        double baseLng = req.near() != null ? req.near().lng() : 77.5946;
        int riderCapacity = req.riderCapacity() != null ? req.riderCapacity() : 2;
        int nRiders = req.riders() != null ? req.riders() : 0;
        int nRestaurants = req.restaurants() != null ? req.restaurants() : 0;
        int nCustomers = req.customers() != null ? req.customers() : 0;
        Instant now = Instant.now();

        List<Dtos.EvalRider> riders = new ArrayList<>();
        for (int i = 0; i < nRiders; i++) {
            String id = "rider_" + shortId();
            double lat = baseLat + ((i % 7) - 3) * 0.0012;
            double lng = baseLng + ((i % 5) - 2) * 0.0012;
            actorRepository.save(new ActorEntity(id, Role.RIDER, "Eval Rider " + (i + 1),
                    null, null, lat, lng, now));
            riderRepository.save(new RiderEntity(id, riderCapacity, true, lat, lng, now));
            locationStore.updateLocation(id, lat, lng, 0.0, 24.0, now);
            riders.add(new Dtos.EvalRider(id, jwtService.issueToken(id, Role.RIDER), riderCapacity));
        }

        List<Dtos.EvalSimpleActor> restaurants = new ArrayList<>();
        for (int i = 0; i < nRestaurants; i++) {
            String id = "rest_" + shortId();
            double lat = baseLat + ((i % 5) - 2) * 0.0005;
            double lng = baseLng + ((i % 5) - 2) * 0.0005;
            actorRepository.save(new ActorEntity(id, Role.RESTAURANT, "Eval Restaurant " + (i + 1),
                    null, null, lat, lng, now));
            restaurants.add(new Dtos.EvalSimpleActor(id, jwtService.issueToken(id, Role.RESTAURANT)));
        }

        List<Dtos.EvalSimpleActor> customers = new ArrayList<>();
        for (int i = 0; i < nCustomers; i++) {
            String id = "cust_" + shortId();
            double lat = baseLat + 0.008 + ((i % 5) - 2) * 0.0015;
            double lng = baseLng + 0.008 + ((i % 5) - 2) * 0.0015;
            actorRepository.save(new ActorEntity(id, Role.CUSTOMER, "Eval Customer " + (i + 1),
                    null, null, lat, lng, now));
            customers.add(new Dtos.EvalSimpleActor(id, jwtService.issueToken(id, Role.CUSTOMER)));
        }

        return new Dtos.EvalActorsResponse(riders, restaurants, customers);
    }

    private String shortId() {
        return UUID.randomUUID().toString().replace("-", "").substring(0, 12);
    }
}
