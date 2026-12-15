package com.prism.prismllmgateway.repository;

import com.prism.prismllmgateway.entity.VirtualKeyEntity;
import org.springframework.data.jpa.repository.JpaRepository;

public interface VirtualKeyRepository extends JpaRepository<VirtualKeyEntity, String> {
}
