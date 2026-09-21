package com.example.bitcomputer.serviceImpl;

import com.example.bitcomputer.Repository.DeptRepository;
import com.example.bitcomputer.Repository.EmployeeRepository;
import com.example.bitcomputer.Repository.UserRepository;
import com.example.bitcomputer.config.CacheConfig;
import com.example.bitcomputer.config.CacheErrorHandlingConfig;
import com.example.bitcomputer.entity.Dept;
import com.example.bitcomputer.jwt.JwtTokenProvider;
import com.example.bitcomputer.model.DeptDTO;
import com.example.bitcomputer.model.UserRegisterDTO;
import com.example.bitcomputer.service.DeptService;
import com.example.bitcomputer.service.UserService;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.ImportAutoConfiguration;
import org.springframework.boot.autoconfigure.cache.CacheAutoConfiguration;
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
 * DeptServiceImpl.findAll() 은 직원 수(employeeCount)를 담는다. 이 수는 DeptServiceImpl
 * 밖(공개 가입 UserServiceImpl.registerUser)에서도 바뀌므로, 그 경로에도 depts 캐시
 * @CacheEvict 를 걸어야 한다 - 안 그러면 새로 가입한 직원이 부서 인원수에 반영되기까지
 * 최대 600초(TTL) 동안 화면에 stale 한 값이 보인다.
 */
@ExtendWith(SpringExtension.class)
@ContextConfiguration(classes = {
        CacheConfig.class, CacheErrorHandlingConfig.class,
        DeptServiceImpl.class, UserServiceImpl.class
})
@ImportAutoConfiguration(CacheAutoConfiguration.class)
@TestPropertySource(properties = "spring.cache.type=simple")
class DeptCacheCrossServiceEvictionTest {

    // 인터페이스 타입으로 주입받는다 - 이 최소 컨텍스트는 Boot 의 AopAutoConfiguration
    // 없이 CacheAutoConfiguration 만 가져오므로 proxyTargetClass=false 기본값이라
    // JDK 인터페이스 프록시가 된다.
    @Autowired
    private DeptService deptService;

    @Autowired
    private UserService userService;

    @MockitoBean
    private DeptRepository deptRepository;

    @MockitoBean
    private EmployeeRepository employeeRepository;

    @MockitoBean
    private UserRepository userRepository;

    @MockitoBean
    private PasswordEncoder passwordEncoder;

    @MockitoBean
    private JwtTokenProvider jwtTokenProvider;

    @MockitoBean
    private TokenBlacklistService tokenBlacklistService;

    @Test
    void registerUserEvictsDeptFindAllCache() {
        when(employeeRepository.findAll()).thenReturn(List.of());
        when(deptRepository.findAll()).thenReturn(List.of(new Dept(1, "내과")));
        when(deptRepository.existsById(1)).thenReturn(true);
        when(userRepository.findByUsername("new.user")).thenReturn(null);
        when(passwordEncoder.encode("pw")).thenReturn("encoded");

        List<DeptDTO> before = deptService.findAll();
        assertThat(before.get(0).getEmployeeCount()).isZero();
        verify(deptRepository, times(1)).findAll();

        UserRegisterDTO request = new UserRegisterDTO();
        request.setName("신입");
        request.setDeptId(1);
        request.setUsername("new.user");
        request.setPassword("pw");
        userService.registerUser(request);

        List<DeptDTO> after = deptService.findAll();
        // evict 가 빠지면 findAll() 이 캐시에서 그대로 나와 findAll() 재호출이
        // deptRepository 를 다시 타지 않는다 - 이 검증으로 그 회귀를 잡는다.
        verify(deptRepository, times(2)).findAll();
        assertThat(after).isNotNull();
    }
}
