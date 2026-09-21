package com.example.bitcomputer.serviceImpl;

import com.example.bitcomputer.Repository.DeptRepository;
import com.example.bitcomputer.Repository.EmployeeRepository;
import com.example.bitcomputer.config.CacheConfig;
import com.example.bitcomputer.config.CacheErrorHandlingConfig;
import com.example.bitcomputer.entity.Dept;
import com.example.bitcomputer.model.DeptDTO;
import com.example.bitcomputer.service.DeptService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.ImportAutoConfiguration;
import org.springframework.boot.autoconfigure.cache.CacheAutoConfiguration;
import org.springframework.cache.CacheManager;
import org.springframework.test.context.ContextConfiguration;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.context.junit.jupiter.SpringExtension;

import java.util.List;
import java.util.Objects;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * DeptServiceImpl.findAll() 의 읽기 캐시와, 부서 생성·개명(@CacheEvict) 이
 * CI compose e2e(test_admin_can_create_dept_and_see_it_in_list) 가 요구하는
 * "생성 직후 목록에 바로 보인다" 를 깨지 않는지 검증한다.
 */
@ExtendWith(SpringExtension.class)
@ContextConfiguration(classes = {CacheConfig.class, CacheErrorHandlingConfig.class, DeptServiceImpl.class})
@ImportAutoConfiguration(CacheAutoConfiguration.class)
@TestPropertySource(properties = "spring.cache.type=simple")
class DeptServiceImplCacheTest {

    // 인터페이스 타입으로 주입받는다 - 이 최소 컨텍스트는 Boot 의 AopAutoConfiguration
    // 없이 CacheAutoConfiguration 만 가져오므로 proxyTargetClass=false 기본값이라
    // JDK 인터페이스 프록시가 된다.
    @Autowired
    private DeptService deptService;

    @MockitoBean
    private DeptRepository deptRepository;

    @MockitoBean
    private EmployeeRepository employeeRepository;

    @Autowired
    private CacheManager cacheManager;

    // Spring TestContext 는 같은 설정 시그니처를 쓰는 테스트 메서드끼리 CacheManager
    // 싱글턴을 재사용한다 - 지우지 않으면 앞 테스트가 채운 캐시가 뒤 테스트로 샌다.
    @BeforeEach
    void clearCaches() {
        cacheManager.getCacheNames()
                .forEach(name -> Objects.requireNonNull(cacheManager.getCache(name)).clear());
    }

    @Test
    void findAllIsCachedOnSecondCall() {
        when(employeeRepository.findAll()).thenReturn(List.of());
        when(deptRepository.findAll()).thenReturn(List.of(new Dept(1, "내과")));

        List<DeptDTO> first = deptService.findAll();
        List<DeptDTO> second = deptService.findAll();

        assertThat(second).hasSize(1);
        assertThat(second.get(0).getDept()).isEqualTo(first.get(0).getDept());
        verify(deptRepository, times(1)).findAll();
        verify(employeeRepository, times(1)).findAll();
    }

    @Test
    void createEvictsFindAllCacheSoNewDeptIsVisibleImmediately() {
        // deptRepository.findAll() 은 두 군데서 불린다: (1) 캐시 대상인
        // DeptServiceImpl.findAll() 자신, (2) create() 내부의 중복 이름 검사
        // (requireNameAvailable, 캐시와 무관하게 항상 DB 를 direct 로 탄다). 그래서
        // "캐시가 있는데 evict 만 빠진" 상태와 "evict 까지 정상 동작" 상태를 셋째
        // 호출(마지막 findAll())의 DB 도달 여부로만 구분해야 한다.
        when(employeeRepository.findAll()).thenReturn(List.of());
        when(deptRepository.findAll())
                .thenReturn(List.of(new Dept(1, "내과")))          // 1: 첫 findAll()
                .thenReturn(List.of(new Dept(1, "내과")))          // 2: create() 의 중복 검사(아직 외과 없음)
                .thenReturn(List.of(new Dept(1, "내과"), new Dept(2, "외과"))); // 3: evict 뒤 재조회
        when(deptRepository.save(any(Dept.class))).thenReturn(new Dept(2, "외과"));

        deptService.findAll();
        verify(deptRepository, times(1)).findAll();

        deptService.create("외과");

        List<DeptDTO> afterCreate = deptService.findAll();
        assertThat(afterCreate).extracting(DeptDTO::getDept).contains("외과");
        // evict 가 빠지면 이 마지막 findAll() 이 캐시(1번 응답)를 그대로 돌려주므로
        // deptRepository.findAll() 은 create() 의 중복 검사까지만(2번) 불린다.
        verify(deptRepository, times(3)).findAll();
    }

    @Test
    void renameEvictsFindAllCache() {
        Dept dept = new Dept(1, "내과");
        Dept renamed = new Dept(1, "내과2");
        when(employeeRepository.findAll()).thenReturn(List.of());
        when(deptRepository.findAll())
                .thenReturn(List.of(dept))     // 1: 첫 findAll()
                .thenReturn(List.of(dept))     // 2: rename() 의 중복 검사(자기 자신은 제외되므로 영향 없음)
                .thenReturn(List.of(renamed)); // 3: evict 뒤 재조회
        when(deptRepository.findById(1)).thenReturn(Optional.of(dept));
        when(deptRepository.save(any(Dept.class))).thenReturn(renamed);

        deptService.findAll();
        verify(deptRepository, times(1)).findAll();

        deptService.rename(1, "내과2");

        List<DeptDTO> afterRename = deptService.findAll();
        assertThat(afterRename).extracting(DeptDTO::getDept).contains("내과2");
        verify(deptRepository, times(3)).findAll();
    }
}
