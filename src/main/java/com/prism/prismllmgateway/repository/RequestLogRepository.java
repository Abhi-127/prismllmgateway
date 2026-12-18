package com.prism.prismllmgateway.repository;

import com.prism.prismllmgateway.entity.RequestLogEntity;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;

import java.time.Instant;
import java.util.List;

public interface RequestLogRepository extends JpaRepository<RequestLogEntity, Long> {

    List<RequestLogEntity> findAllByOrderByCreatedAtDesc(Pageable pageable);

    List<RequestLogEntity> findByVirtualKeyOrderByCreatedAtDesc(String virtualKey, Pageable pageable);

    List<RequestLogEntity> findByCreatedAtAfter(Instant since);
}