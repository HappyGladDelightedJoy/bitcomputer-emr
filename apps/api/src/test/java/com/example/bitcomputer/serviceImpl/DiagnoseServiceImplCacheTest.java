package com.example.bitcomputer.serviceImpl;

import com.example.bitcomputer.Repository.DiagnoseRepository;
import com.example.bitcomputer.config.CacheConfig;
import com.example.bitcomputer.config.CacheErrorHandlingConfig;
import com.example.bitcomputer.entity.Diagnose;
import com.example.bitcomputer.model.DiagnoseDTO;
import com.example.bitcomputer.model.PaginatedResponse;
import com.example.bitcomputer.service.DiagnoseService;
import org.apache.poi.ss.usermodel.Row;
import org.apache.poi.ss.usermodel.Sheet;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.ImportAutoConfiguration;
import org.springframework.boot.autoconfigure.cache.CacheAutoConfiguration;
import org.springframework.cache.CacheManager;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageImpl;
import org.springframework.data.domain.Pageable;
import org.springframework.test.context.ContextConfiguration;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.context.junit.jupiter.SpringExtension;

import java.util.Objects;

import java.io.File;
import java.io.FileOutputStream;
import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * DiagnoseServiceImpl 의 읽기 캐시(@Cacheable/@CacheEvict) 동작을 실제 Spring AOP
 * 프록시로 검증한다. spring.cache.type=simple 이라 실제 Redis 는 필요 없다 -
 * ConcurrentMapCacheManager 도 같은 Cache SPI 를 구현하므로 적중이 repository 재호출을
 * 막는지는 백엔드와 무관하게 검증할 수 있다.
 */
@ExtendWith(SpringExtension.class)
@ContextConfiguration(classes = {CacheConfig.class, CacheErrorHandlingConfig.class, DiagnoseServiceImpl.class})
@ImportAutoConfiguration(CacheAutoConfiguration.class)
@TestPropertySource(properties = "spring.cache.type=simple")
class DiagnoseServiceImplCacheTest {

    // 인터페이스 타입으로 주입받는다 - @EnableCaching 프록시가 이 테스트(최소 컨텍스트,
    // Boot 의 AopAutoConfiguration 없이 CacheAutoConfiguration 만 가져온다)에서는
    // proxyTargetClass=false 기본값이라 JDK 인터페이스 프록시가 되고, 구현 클래스
    // 타입으로는 주입이 안 된다(BeanNotOfRequiredTypeException) - 실제 프로덕션에서도
    // DiagnoseController 는 이 인터페이스로만 의존한다.
    @Autowired
    private DiagnoseService diagnoseService;

    @MockitoBean
    private DiagnoseRepository diagnoseRepository;

    @Autowired
    private CacheManager cacheManager;

    // Spring TestContext 는 같은 설정 시그니처를 쓰는 테스트 메서드끼리 ApplicationContext
    // (따라서 CacheManager 싱글턴)를 재사용한다 - 지우지 않으면 앞 테스트가 채운 캐시
    // 항목이 뒤 테스트로 새어 들어간다(특히 search(null,null,null,0,50) 키는 여러
    // 테스트가 공유한다).
    @BeforeEach
    void clearCaches() {
        cacheManager.getCacheNames()
                .forEach(name -> Objects.requireNonNull(cacheManager.getCache(name)).clear());
    }

    @Test
    void searchIsCachedOnSecondCallWithSameArgs() {
        Diagnose entity = new Diagnose(1, "A01", "감기", 1, 1, 3);
        Page<Diagnose> page = new PageImpl<>(List.of(entity));
        when(diagnoseRepository.findByCodeContainingIgnoreCaseOrNameContainingIgnoreCase(
                anyString(), anyString(), any(Pageable.class))).thenReturn(page);

        PaginatedResponse<DiagnoseDTO> first = diagnoseService.search(null, null, null, 0, 50);
        PaginatedResponse<DiagnoseDTO> second = diagnoseService.search(null, null, null, 0, 50);

        assertThat(second.getItems()).hasSize(1);
        assertThat(second.getItems().get(0).getCode()).isEqualTo(first.getItems().get(0).getCode());
        verify(diagnoseRepository, times(1))
                .findByCodeContainingIgnoreCaseOrNameContainingIgnoreCase(anyString(), anyString(), any(Pageable.class));
    }

    @Test
    void searchWithNoQueryIsCached_defaultListIsTheHeaviestPathAndMustNotBeExcluded() {
        // ViewDataBase.tsx 는 화면 진입 시 query 를 아예 보내지 않는다(빈 검색어 기본
        // 목록). 제일 무거운 쿼리라 캐시 조건에서 빠지면 안 된다.
        when(diagnoseRepository.findByCodeContainingIgnoreCaseOrNameContainingIgnoreCase(
                anyString(), anyString(), any(Pageable.class))).thenReturn(new PageImpl<>(List.of()));

        diagnoseService.search(null, null, null, 0, 50);
        diagnoseService.search(null, null, null, 0, 50);

        verify(diagnoseRepository, times(1))
                .findByCodeContainingIgnoreCaseOrNameContainingIgnoreCase(anyString(), anyString(), any(Pageable.class));
    }

    @Test
    void searchWithDifferentArgsIsNotCachedTogether() {
        when(diagnoseRepository.findByCodeContainingIgnoreCaseOrNameContainingIgnoreCase(
                anyString(), anyString(), any(Pageable.class))).thenReturn(new PageImpl<>(List.of()));

        diagnoseService.search("A01", null, null, 0, 50);
        diagnoseService.search("A02", null, null, 0, 50);

        verify(diagnoseRepository, times(2))
                .findByCodeContainingIgnoreCaseOrNameContainingIgnoreCase(anyString(), anyString(), any(Pageable.class));
    }

    @Test
    void getByIdIsCachedOnSecondCall() {
        Diagnose entity = new Diagnose(1, "A01", "감기", 1, 1, 3);
        when(diagnoseRepository.findById(1)).thenReturn(Optional.of(entity));

        DiagnoseDTO first = diagnoseService.getById(1);
        DiagnoseDTO second = diagnoseService.getById(1);

        assertThat(second.getCode()).isEqualTo(first.getCode());
        verify(diagnoseRepository, times(1)).findById(1);
    }

    @Test
    void uploadFromExcelEvictsSearchCache() throws Exception {
        when(diagnoseRepository.findByCodeContainingIgnoreCaseOrNameContainingIgnoreCase(
                anyString(), anyString(), any(Pageable.class))).thenReturn(new PageImpl<>(List.of()));

        diagnoseService.search(null, null, null, 0, 50);
        diagnoseService.search(null, null, null, 0, 50);
        verify(diagnoseRepository, times(1))
                .findByCodeContainingIgnoreCaseOrNameContainingIgnoreCase(anyString(), anyString(), any(Pageable.class));

        File headerOnlyWorkbook = createHeaderOnlyXlsx();
        diagnoseService.uploadFromExcel(headerOnlyWorkbook);

        diagnoseService.search(null, null, null, 0, 50);
        verify(diagnoseRepository, times(2))
                .findByCodeContainingIgnoreCaseOrNameContainingIgnoreCase(anyString(), anyString(), any(Pageable.class));
    }

    private File createHeaderOnlyXlsx() throws Exception {
        File file = File.createTempFile("diagnose-upload-test", ".xlsx");
        file.deleteOnExit();
        try (XSSFWorkbook workbook = new XSSFWorkbook()) {
            Sheet sheet = workbook.createSheet("Sheet1");
            Row header = sheet.createRow(0);
            header.createCell(0).setCellValue("code");
            header.createCell(1).setCellValue("name");
            try (FileOutputStream out = new FileOutputStream(file)) {
                workbook.write(out);
            }
        }
        return file;
    }
}
