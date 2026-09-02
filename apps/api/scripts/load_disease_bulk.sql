-- disease 마스터를 CSV 로 한 번에 적재한다.
--
-- **입력 CSV 는 먼저 CR 을 제거해야 한다.**
--
--   tr -d '\r' < disease_bulk.csv > disease_bulk_clean.csv
--
-- 엑셀에서 나온 CSV 는 CRLF 개행이 섞여 있다. `LINES TERMINATED BY '\n'` 로
-- 읽으면 마지막 필드 끝에 `\r` 이 남아 name_en 이 오염된다.
--
-- **`ESCAPED BY ''` 인 이유 — 여기가 조용히 깨지던 자리다.**
--
-- 예전에는 `ESCAPED BY '\'` 였다. 그러면 MySQL 이 행 끝의 백슬래시를
-- 이스케이프로 읽어 **다음 줄을 이어 붙인다.** 실제 데이터에 그런 행이 있다:
--
--   K669,복막의 상세불명 장애,Disorder of peritoneum/ unspecified\
--
-- 두 행이 한 행이 되고, 필드 수가 어긋나면서 뒤가 연쇄적으로 무너진다.
-- GCP PoC 에서 50,941 건 중 3,347 건(6.5%)만 들어간 채 **에러 없이** 끝났다.
-- 적재 후 반드시 건수를 확인한다:
--
--   SELECT COUNT(*) FROM disease;   -- 50941 이어야 한다
SET NAMES utf8mb4;
SET FOREIGN_KEY_CHECKS = 0;
SET UNIQUE_CHECKS = 0;

LOAD DATA LOCAL INFILE '/absolute/path/to/disease_bulk_clean.csv'
  INTO TABLE disease
  CHARACTER SET utf8mb4
  FIELDS TERMINATED BY ','
  OPTIONALLY ENCLOSED BY '"'
  ESCAPED BY ''
  LINES TERMINATED BY '\n'
  IGNORE 0 LINES
  (code, `name`, name_en);

SET FOREIGN_KEY_CHECKS = 1;
SET UNIQUE_CHECKS = 1;

SELECT COUNT(*) AS disease_loaded FROM disease;
