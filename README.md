# INJACKING

## 커밋 가이드

### 커밋 메시지 컨벤션

권장 형식은 `타입(범위): 변경 내용`입니다. 범위는 생략할 수 있으며, 제목에는 무엇을 바꿨는지 짧고 구체적으로 적습니다.

| 타입 | 용도 | 예시 |
| --- | --- | --- |
| `feat` | 기능 추가 | `feat(analysis): MyBatis 분석 규칙 추가` |
| `fix` | 오류 수정 | `fix(report): HTML 특수문자 이스케이프 수정` |
| `docs` | 문서 변경 | `docs: 커밋 가이드 추가` |
| `refactor` | 동작을 유지하는 구조 개선 | `refactor(ui): 결과 표시 로직 분리` |
| `test` | 테스트 추가·수정 | `test(analysis): SQL 탐지 회귀 사례 추가` |
| `chore` | 설정·관리 작업 | `chore: 빌드 산출물 제외 설정 추가` |

하나의 커밋에는 하나의 목적을 담고, `수정`, `작업 완료`처럼 내용이 드러나지 않는 제목은 피합니다. 복잡한 변경은 본문에 이유와 검증 결과를 덧붙입니다.

### 주의사항

- 커밋 전 `git diff --cached`로 실제 포함될 내용을 확인하고, 코드 변경 시 `./test.sh` 또는 `test.bat`가 통과하는지 확인합니다.
- `.gitignore`에서 제외하는 `build/`, `target/`, `out/`, `*.class`, `reports/` 등은 강제로 추가하지 않습니다.
- 비밀번호, 토큰, 개인 설정, 실제 서비스의 소스·보고서 등 민감한 자료를 커밋하지 않습니다.
- 잘못 스테이징한 파일은 `git restore --staged "파일 경로"`로 제외할 수 있습니다. 작업 파일은 유지됩니다. 최초 커밋 전에는 대신 `git rm --cached -- "파일 경로"`를 사용합니다.
- `pull`이나 `push`가 이력 차이로 실패하면 원인을 확인하고 팀의 병합 방식에 따라 해결합니다. 충돌 표시를 제거한 뒤 다시 검증하고 커밋하세요.
- 공유 브랜치에서 `git push --force`, `git reset --hard` 등 이력이나 작업 내용을 잃을 수 있는 명령은 신중히 사용합니다.

## 서비스 소개

Java 백엔드 소스에서 SQL Injection 위험 후보를 찾고, 원본과 수정 예시를 비교하는 **Java Swing 정적 분석 MVP**입니다. Java 파일, MyBatis XML 파일, 프로젝트 폴더를 입력할 수 있습니다.

## 실행

**JDK 17 이상**이 필요합니다. JRE만으로는 Java AST 분석에 필요한 `jdk.compiler` 모듈을 사용할 수 없습니다. 외부 라이브러리, Maven, Gradle, DB 연결, API 키는 필요 없습니다.

macOS / Linux:

```sh
./build.sh
java -jar build/injacking.jar
```

Windows (명령 프롬프트):

```bat
build.bat
java -jar build\injacking.jar
```

JAR 파일을 더블 클릭할 수도 있지만, 운영체제의 JAR 연결 설정에 따라 터미널 실행이 필요할 수 있습니다. 다른 PC로 배포할 때에는 `build/injacking.jar` 파일과 JDK 17 이상이 있으면 됩니다. 검사 대상 프로젝트의 의존성을 설치하거나 빌드할 필요가 없습니다.

## 사용 흐름

1. **프로젝트 폴더** 또는 **소스 파일**을 선택합니다. **데모**로 검색·정렬·MyBatis 예제를 바로 살펴볼 수도 있습니다.
2. 검사가 끝나면 위험도, 파일, 위치로 결과를 확인합니다. 검색 필터와 파일 트리로 검토 범위를 좁힙니다.
3. 결과를 선택해 위험 이유와 원본/수정 예시를 비교하고 소스 문맥을 확인합니다. **비교 크게 보기**로 코드 비교 영역을 펼칠 수 있습니다.
4. 수정 예시를 복사해 IDE에서 실제 변수·반환형·SQL 의미에 맞춰 적용합니다. 원본 파일을 자동으로 수정하지 않습니다.
5. **재검사**로 변경 후 결과를 확인합니다. JSON / HTML 보고서를 저장해 리뷰에 사용합니다.

수정 예시는 완성된 패치가 아닙니다. 프로젝트 의존성과 타입 전체를 해석하지 않으므로 자동 적용하지 않습니다. 값은 바인딩하고, 정렬 컬럼·방향처럼 바인딩할 수 없는 SQL 구조는 고정된 허용 값으로 매핑해야 합니다.

## 탐지 범위

| 대상 | 검사 내용 |
| --- | --- |
| JDBC | `executeQuery`, `executeUpdate`, `execute`, `executeLargeUpdate`, `addBatch` 등에 동적으로 구성한 SQL 전달 |
| PreparedStatement | `prepareStatement` / `prepareCall`에 전달하기 전에 문자열 연결로 SQL을 구성하는 패턴 |
| Spring JDBC | JdbcTemplate의 query/update 계열 SQL 인수 |
| JPA / Hibernate | `createQuery`, `createNativeQuery`의 동적 SQL / JPQL |
| MyBatis | Mapper XML과 SQL 애너테이션의 `${...}` 문자열 직접 치환 |
| 정렬 | `ORDER BY` 동적 삽입에 대해 허용 컬럼·방향 매핑 안내 |

Java의 주석·문자열을 단순 검색하는 대신 JDK 컴파일러의 **구문 트리(AST)**를 읽습니다. 변수 대입, Java 정수 오버플로를 반영한 상수 분기, 문자열 연결, StringBuilder / format, 로컬 Map·List·배열과 별칭을 추적합니다. 고정 문자열의 `equals` 허용 목록, 제한된 반복문과 소스에 있는 메서드 반환값도 분석합니다. 대상 애플리케이션을 실행하거나 컴파일·빌드하지 않으며 애너테이션 프로세서도 실행하지 않습니다.

MyBatis XML은 외부 DTD·엔터티 로딩을 차단한 상태로 파싱합니다. 일반적인 mapper DOCTYPE 선언은 허용하지만 사용자 정의 엔터티 선언은 분석 알림으로 처리합니다. SQL 값의 `#{...}` 바인딩과 문자열 삽입 `${...}`를 구분합니다.

## 데모 시나리오

- `samples/vulnerable/ProductSearchRepository.java`: 중고거래 상품 검색어를 SQL에 연결한 코드. 바인딩 수정안을 검토합니다.
- `samples/vulnerable/ProductListRepository.java`: 목록 조회의 정렬 컬럼·방향을 연결한 코드. 정렬 허용 값 매핑을 검토합니다.
- `samples/vulnerable/ProductMapper.xml`: MyBatis 검색·정렬 문자열 치환.
- `samples/safe/`: 값 바인딩과 고정된 정렬 선택지를 사용한 비교 예제.

```sh
java -jar build/injacking.jar --demo
java -jar build/injacking.jar samples/vulnerable
```

## CLI / 보고서

```sh
java -jar build/injacking.jar --scan samples/vulnerable
java -jar build/injacking.jar --scan samples/safe
java -jar build/injacking.jar --scan /path/to/project --json result.json --html result.html
```

CLI 종료 코드: `0` = 위험 후보 미탐지, `1` = 위험 후보 탐지, `2` = 오류 또는 분석 알림으로 불완전한 검사. CLI 보고서는 기존 파일을 덮어쓰지 않으므로 새 파일명을 사용하세요. HTML 보고서는 오프라인에서 열 수 있습니다. 보고서에는 소스 코드 일부와 로컬 경로가 포함됩니다.

## 분석의 한계

- 지원 패턴의 위험 **후보**를 찾는 MVP입니다. 탐지 0건은 안전성 인증이 아닙니다. 신뢰도는 패턴에 대한 판단이며 실제 공격 가능성을 입증하지 않습니다.
- 메서드/파일 간에는 소스로 확인 가능한 반환값과 필드·반환 타입 일부를 해석합니다. 완전한 호출 그래프·taint 분석은 아니며 reflection, 런타임 생성 SQL, 커스텀 DB 래퍼, 저장 프로시저 내부와 모든 프레임워크·API를 완전히 분석하지 않습니다. 외부에서 호출 가능한 메서드는 매개변수를 미확인 값으로 검사하므로 호출부가 안전한 경우에도 후보가 나올 수 있습니다.
- 외부 입력 도달 여부와 프로젝트의 사용자 정의 검증 함수는 완전히 판정하지 않습니다. 검증된 값의 연결에서도 오탐할 수 있고, 복잡한 데이터 흐름에서는 미탐할 수 있습니다.
- Java 소스는 실행 중인 JDK가 이해하는 문법까지 파싱합니다. 미래 버전 문법·깨진 파일은 분석 알림을 확인하세요. 의존성이 없는 import는 구문 파싱에 영향을 주지 않습니다.
- UTF-8 파일을 지원합니다. 파일당 2 MiB, 검사당 최대 10,000개 소스 파일로 제한합니다. 제한·읽기 실패·구문 오류는 알림으로 표시합니다.
- 정확히 계산할 수 있는 단순 `for`는 최대 8회 펼치고, 그 밖의 반복문은 변경 가능한 값을 보수적으로 합칩니다. 로컬 컬렉션은 최대 64개 항목을 추적하며 외부로 전달된 객체는 변경될 수 있다고 처리합니다. 반환값 요약은 호출 깊이 8, 메서드 소스 16,000자, 전체 요약 소스 8,000,000자까지입니다. 파일별 구문 순회 100,000회·깊이 512 제한을 넘으면 불완전 분석 알림을 남깁니다.
- `.git`, `.svn`, `.hg`, `.idea`, `.gradle`, `target`, `build`, `out`, `bin`, `node_modules`, `.settings` 하위 폴더와 심볼릭 링크는 건너뜁니다. 제외 수는 파일과 디렉터리 항목 수이며 폴더 내부 파일 수를 의미하지 않습니다.
- 전체 XML 파일을 읽되 루트가 `mapper`인 MyBatis SQL 요소만 탐지합니다. `<include>`의 프로젝트 간 해석과 XML 속성의 SQL 생성은 지원하지 않습니다.
- 소스는 로컬에서 읽으며 네트워크 업로드를 하지 않습니다. 검사 대상의 코드를 실행하거나 변경하지 않습니다.

## 개발 / 검증

```sh
./test.sh
# Windows: test.bat
```

표준 Java만 사용하는 회귀 테스트로 탐지/미탐지 사례, 문법 오류, 줄 번호, 디렉터리 제외, 취소, 보고서 이스케이프 등을 검사합니다.

검사기 회귀 테스트는 165개입니다. 상수 분기·오버플로, 제네릭 경계 타입, 메서드 반환값, 허용 목록, 객체 별칭과 외부 전달, 반복·예외 경로, 복수의 format 템플릿, MyBatis XML 위치, 빈 폴더와 불완전 분석 표시를 확인합니다.

데스크톱 환경에서는 선택적으로 화면 통합 검증을 실행할 수 있습니다.

```sh
sh scripts/verify-ui.sh
```

초기 화면, 결과 선택, 검색, 파일별 필터, 비교 확대/복원, 최소 창 크기, 분석 알림, 검사 중지 등 14개 동작을 검증합니다. 화면 렌더링 이미지는 `work/verification/ui/`에 저장합니다.

대규모 검증은 [OWASP BenchmarkJava](https://github.com/OWASP-Benchmark/BenchmarkJava), [mall](https://github.com/macrozheng/mall)의 소스를 각각 `work/large-validation/build/BenchmarkJava`, `work/large-validation/build/mall`에 준비한 뒤 실행합니다. 검사 대상의 빌드 스크립트는 실행하지 않습니다.

```sh
python3 scripts/verify-large.py
python3 scripts/verify-oracle.py
sh scripts/verify-ui.sh work/verification/ui-large work/large-validation/build/synthetic-500 4000
```

규모 검증은 실제 프로젝트, 500개 모듈의 2,501개 파일·예상 후보 4,000건, 파일 수 제한을 확인합니다. 대규모 화면 검증은 총 18개 동작을 확인합니다. 큰 프로젝트의 파일 트리는 상위 폴더만 펼쳐 표시합니다. 생성 검증은 고정 seed의 1,200개 사례를 직접 작성한 Java 계산 프로그램과 비교하며, `--seed 0xc0ffee`처럼 seed를 바꿀 수 있습니다.

[NIST Juliet Java 1.3](https://samate.nist.gov/SARD/test-suites/111)의 ZIP을 `work/large-validation/build/juliet-java-1.3.zip`에 준비하면 `python3 scripts/verify-juliet.py`로 별도 검증할 수 있습니다. 공식 SHA-256을 확인한 뒤 CWE-89 소스만 추출하며, NIST 코드는 실행하지 않습니다. 정답의 위험 SQL 호출 위치와 `good*` 메서드의 SQL 호출을 비교하고 공용·모호한 호출은 통계에서 제외합니다.

각 실행의 JSON 보고서, 정답 비교, 소스 커밋, 실행 시간·최대 RSS, JAR 해시는 `work/large-validation/reports/`에 남습니다. OWASP 비교는 SQLi 정답 파일 504개에 대한 파일 단위 진단이며, NIST 비교는 명시된 호출 위치의 일부 집합입니다. 공식 점수표나 실제 서비스의 오탐·미탐률로 일반화하지 마세요. 소규모 생성 사례의 정확도와 공개 벤치마크의 수치는 별도로 봐야 합니다.

화면은 블랙·그레이·화이트로 구성하고, 검사 파일·검토 항목·알림 수를 한 줄로 표시합니다. 결과를 선택할 때 코드 비교가 열리고, 위험 이유와 추적 경로는 `검토 근거` 탭에서 확인합니다. 분석 알림이 있거나 검사할 소스가 없으면 전체 검사가 완료된 것으로 표시하지 않습니다.

```text
src/main/java/io/injacking/
  Main.java                 GUI / CLI 진입점
  DemoProject.java          JAR에 포함된 예제 추출
  analysis/                 Java AST · MyBatis XML · 프로젝트 탐색
  model/                    결과, 위험도, 분석 알림
  report/                   JSON / HTML 내보내기
  ui/                       Swing 화면
src/main/resources/demo/    내장 데모
src/test/java/              의존성 없는 회귀 테스트
samples/                   취약 / 개선 예제
```

다음 확장 후보: 호출 문맥을 반영한 taint 분석, 프레임워크 타입 해석, reflection의 설정 해석, 사용자 정의 규칙/제외 설정, SARIF 출력, 검증된 코드 변환만 제공하는 자동 수정.

## 수정 방향의 근거

- [OWASP SQL Injection Prevention Cheat Sheet](https://cheatsheetseries.owasp.org/cheatsheets/SQL_Injection_Prevention_Cheat_Sheet.html): 값의 매개변수 바인딩, SQL 구조의 허용 값 매핑.
- [MyBatis Mapper XML 문서](https://mybatis.org/mybatis-3/sqlmap-xml.html): `#{}` 매개변수와 `${}` 문자열 치환의 차이.
- [Apache Commons Codec Base64 문서](https://commons.apache.org/proper/commons-codec/apidocs/org/apache/commons/codec/binary/Base64.html): 직접 연결된 인코딩/디코딩 경로는 입력의 동적 여부를 유지합니다. Base64를 SQL 입력 검증이나 바인딩의 대체 수단으로 취급하지 않습니다.
