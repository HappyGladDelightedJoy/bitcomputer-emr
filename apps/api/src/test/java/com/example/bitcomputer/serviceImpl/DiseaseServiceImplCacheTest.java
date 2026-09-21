package com.example.bitcomputer.serviceImpl;

import com.example.bitcomputer.Repository.DiseaseRepository;
import com.example.bitcomputer.config.CacheConfig;
import com.example.bitcomputer.config.CacheErrorHandlingConfig;
import com.example.bitcomputer.entity.Disease;
import com.example.bitcomputer.model.DiseaseDTO;
import com.example.bitcomputer.model.PaginatedResponse;
import com.example.bitcomputer.service.DiseaseService;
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

import java.io.File;
import java.io.FileOutputStream;
import java.util.List;
import java.util.Objects;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(SpringExtension.class)
@ContextConfiguration(classes = {CacheConfig.class, CacheErrorHandlingConfig.class, DiseaseServiceImpl.class})
@ImportAutoConfiguration(CacheAutoConfiguration.class)
@TestPropertySource(properties = "spring.cache.type=simple")
class DiseaseServiceImplCacheTest {

    // 인터페이스 타입으로 주입받는다 - 이 최소 컨텍스트는 Boot 의 AopAutoConfiguration
    // 없이 CacheAutoConfiguration 만 가져오므로 proxyTargetClass=false 기본값이라
    // JDK 인터페이스 프록시가 된다.
    @Autowired
    private DiseaseService diseaseService;

    @MockitoBean
    private DiseaseRepository diseaseRepository;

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
    void searchIsCachedOnSecondCallWithSameArgs() {
        Disease entity = new Disease(1, "J00", "급성비인두염", "Common cold");
        Page<Disease> page = new PageImpl<>(List.of(entity));
        when(diseaseRepository.searchByCodeOrNameOrNameEn(anyString(), anyString(), any(Pageable.class)))
                .thenReturn(page);

        PaginatedResponse<DiseaseDTO> first = diseaseService.search(null, null, null, 0, 50);
        PaginatedResponse<DiseaseDTO> second = diseaseService.search(null, null, null, 0, 50);

        assertThat(second.getItems()).hasSize(1);
        assertThat(second.getItems().get(0).getCode()).isEqualTo(first.getItems().get(0).getCode());
        verify(diseaseRepository, times(1))
                .searchByCodeOrNameOrNameEn(anyString(), anyString(), any(Pageable.class));
    }

    @Test
    void searchWithNoQueryIsCached_defaultListIsTheHeaviestPathAndMustNotBeExcluded() {
        when(diseaseRepository.searchByCodeOrNameOrNameEn(anyString(), anyString(), any(Pageable.class)))
                .thenReturn(new PageImpl<>(List.of()));

        diseaseService.search(null, null, null, 0, 50);
        diseaseService.search(null, null, null, 0, 50);

        verify(diseaseRepository, times(1))
                .searchByCodeOrNameOrNameEn(anyString(), anyString(), any(Pageable.class));
    }

    @Test
    void getByIdIsCachedOnSecondCall() {
        Disease entity = new Disease(1, "J00", "급성비인두염", "Common cold");
        when(diseaseRepository.findById(1)).thenReturn(Optional.of(entity));

        DiseaseDTO first = diseaseService.getById(1);
        DiseaseDTO second = diseaseService.getById(1);

        assertThat(second.getCode()).isEqualTo(first.getCode());
        verify(diseaseRepository, times(1)).findById(1);
    }

    @Test
    void uploadFromExcelEvictsSearchCache() throws Exception {
        when(diseaseRepository.searchByCodeOrNameOrNameEn(anyString(), anyString(), any(Pageable.class)))
                .thenReturn(new PageImpl<>(List.of()));

        diseaseService.search(null, null, null, 0, 50);
        diseaseService.search(null, null, null, 0, 50);
        verify(diseaseRepository, times(1))
                .searchByCodeOrNameOrNameEn(anyString(), anyString(), any(Pageable.class));

        File headerOnlyWorkbook = createHeaderOnlyXlsx();
        diseaseService.uploadFromExcel(headerOnlyWorkbook);

        diseaseService.search(null, null, null, 0, 50);
        verify(diseaseRepository, times(2))
                .searchByCodeOrNameOrNameEn(anyString(), anyString(), any(Pageable.class));
    }

    private File createHeaderOnlyXlsx() throws Exception {
        File file = File.createTempFile("disease-upload-test", ".xlsx");
        file.deleteOnExit();
        try (XSSFWorkbook workbook = new XSSFWorkbook()) {
            Sheet sheet = workbook.createSheet("Sheet1");
            Row header = sheet.createRow(0);
            header.createCell(0).setCellValue("code");
            header.createCell(1).setCellValue("name");
            header.createCell(2).setCellValue("name_en");
            try (FileOutputStream out = new FileOutputStream(file)) {
                workbook.write(out);
            }
        }
        return file;
    }
}
