package com.example.bitcomputer.controller;

import com.example.bitcomputer.Repository.DeptRepository;
import com.example.bitcomputer.Repository.EmployeeRepository;
import com.example.bitcomputer.config.CacheConfig;
import com.example.bitcomputer.config.CacheErrorHandlingConfig;
import com.example.bitcomputer.entity.Dept;
import com.example.bitcomputer.entity.Employee;
import com.example.bitcomputer.entity.Role;
import com.example.bitcomputer.jwt.JwtTokenProvider;
import com.example.bitcomputer.model.DeptDTO;
import com.example.bitcomputer.model.UserRegisterDTO;
import com.example.bitcomputer.service.DeptService;
import com.example.bitcomputer.serviceImpl.DeptServiceImpl;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.ImportAutoConfiguration;
import org.springframework.boot.autoconfigure.cache.CacheAutoConfiguration;
import org.springframework.http.ResponseEntity;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.context.ContextConfiguration;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.context.junit.jupiter.SpringExtension;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * /api/admin/users(직원 생성)는 부서 인원수(DeptServiceImpl.findAll 의 employeeCount)를
 * 바꾸지만 DeptServiceImpl 밖(AdminController)이라 별도로 depts 캐시를 evict 해야 한다.
 */
@ExtendWith(SpringExtension.class)
@ContextConfiguration(classes = {
        CacheConfig.class, CacheErrorHandlingConfig.class,
        DeptServiceImpl.class, AdminController.class
})
@ImportAutoConfiguration(CacheAutoConfiguration.class)
@TestPropertySource(properties = "spring.cache.type=simple")
class AdminControllerDeptCacheEvictionTest {

    @Autowired
    private AdminController adminController;

    // 인터페이스 타입으로 주입받는다 - 이 최소 컨텍스트는 Boot 의 AopAutoConfiguration
    // 없이 CacheAutoConfiguration 만 가져오므로 proxyTargetClass=false 기본값이라
    // JDK 인터페이스 프록시가 된다. AdminController 는 인터페이스가 없어 CGLIB
    // 프록시가 되므로 구체 타입 그대로 주입해도 된다.
    @Autowired
    private DeptService deptService;

    @MockitoBean
    private EmployeeRepository employeeRepository;

    @MockitoBean
    private DeptRepository deptRepository;

    @MockitoBean
    private PasswordEncoder passwordEncoder;

    @MockitoBean
    private JwtTokenProvider jwtTokenProvider;

    @AfterEach
    void clearSecurityContext() {
        SecurityContextHolder.clearContext();
    }

    @Test
    void createUserEvictsDeptFindAllCache() {
        Employee superUser = new Employee(1, "관리자", 1, Role.SUPER_USER, "admin", "hash", null);
        when(employeeRepository.findByUsername("admin")).thenReturn(superUser);
        when(employeeRepository.findByUsername("new.user")).thenReturn(null);
        when(passwordEncoder.encode("pw")).thenReturn("encoded");
        when(deptRepository.findAll()).thenReturn(List.of(new Dept(1, "내과")));
        when(employeeRepository.findAll()).thenReturn(List.of());

        SecurityContextHolder.getContext().setAuthentication(
                new UsernamePasswordAuthenticationToken("admin", null, List.of()));

        List<DeptDTO> before = deptService.findAll();
        assertThat(before.get(0).getEmployeeCount()).isZero();
        verify(deptRepository, times(1)).findAll();

        UserRegisterDTO request = new UserRegisterDTO();
        request.setName("신입");
        request.setDeptId(1);
        request.setUsername("new.user");
        request.setPassword("pw");
        ResponseEntity<String> response = adminController.createUser(request, null);

        assertThat(response.getStatusCode().is2xxSuccessful()).isTrue();

        deptService.findAll();
        // evict 가 빠지면 이 두 번째 findAll() 도 캐시에서 나와 deptRepository 를
        // 다시 타지 않는다.
        verify(deptRepository, times(2)).findAll();
    }
}
