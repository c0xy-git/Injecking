# INJACKING API 명세

INJACKING의 호출 인터페이스는 CLI와 Java 코드로 제공됩니다. 스캔과 보고서 생성은 로컬에서 실행합니다.

## CLI

```sh
java -jar build/injacking.jar --scan <파일이나 폴더> [--json <새 파일>] [--html <새 파일>]
```

| 인자 | 용도 |
| --- | --- |
| `--scan 경로` | 파일 하나 또는 디렉터리를 검사합니다. 입력 대상은 Java 소스(`.java`)와 MyBatis 매퍼(`.xml`)입니다. |
| `--json 경로` | 전체 검사 결과를 UTF-8 JSON으로 저장합니다. |
| `--html 경로` | 검사 결과를 브라우저에서 열 수 있는 HTML로 저장합니다. |

입력 경로는 필수입니다. 출력 옵션은 각각 생략하거나 함께 사용할 수 있습니다. 출력 경로의 상위 폴더는 미리 준비하고, CLI 실행마다 새 파일명을 사용합니다. 검사 요약과 후보는 표준 출력, 진행 상황과 분석 알림은 표준 오류로 보냅니다.

| 종료 코드 | 의미 |
| --- | --- |
| `0` | 검사 완료, 탐지 후보 없음 |
| `1` | 검사 완료, 탐지 후보가 한 건 이상 있음 |
| `2` | 잘못된 인자, 입출력 오류 또는 분석이 불완전함 |

JAR을 옵션 없이 실행하면 Swing 화면이 열립니다. `--demo`는 화면에서 내장 예제를 검사하고, CLI의 `--scan --demo`도 같은 예제를 사용합니다.

## Java 호출 인터페이스

```java
import io.injacking.analysis.ProjectScanner;
import io.injacking.model.ScanReport;
import java.nio.file.Path;

ScanReport report = new ProjectScanner().scan(
    Path.of("samples/vulnerable"),
    () -> false,
    message -> System.err.println(message)
);
```

`scan(Path input, BooleanSupplier cancelled, Consumer<String> progress)`는 `ScanReport`를 반환하며 경로 오류에서는 `IOException`을 던질 수 있습니다. `cancelled`가 참을 반환하면 멈추고, `progress`는 진행 메시지를 받습니다. 보고서는 `ReportExporter.writeJson(report, output)` 또는 `writeHtml(report, output)`로 저장할 수 있습니다. Java 메서드에서 저장할 경로와 덮어쓰기 여부는 호출자가 관리합니다.

## JSON 결과

| 필드 | 타입 | 의미 |
| --- | --- | --- |
| `tool`, `version`, `exportedAt` | 문자열 | 도구 이름, 애플리케이션 버전, UTC 내보내기 시각 |
| `root` | 문자열 | 검사 대상으로 지정한 로컬 경로 |
| `scannedFiles` | 문자열 배열 | 검사한 파일 경로 |
| `findings` | 객체 배열 | 탐지 규칙, 위치, 원문과 근거 |
| `issues` | 객체 배열 | 처리하지 못한 항목의 `file`과 `message` |
| `cancelled` | 불리언 | 중단 여부 |
| `durationMillis`, `skippedFilesOrDirectories` | 정수 | 소요 시간(ms), 건너뛴 탐색 항목 수 |
| `limitation` | 문자열 | 결과를 해석할 때 고려할 분석 범위 |

`findings` 항목은 `ruleId`, `severity`, `confidence`, `file`, `line`, `column`, `endLine`, `originalStartLine`, `title`, `reason`, `recommendation`, `originalCode`, `suggestedCode`, `trace`를 포함합니다. 줄 번호와 열 번호는 1부터 시작하고, `trace`는 값의 추적 경로를 담은 문자열 배열입니다. `confidence`는 코드 패턴 판단에 대한 신뢰도입니다.

`suggestedCode`에는 생성된 수정 예시가 들어갑니다. 예시는 실제 프로젝트에 맞춰 검토 후 적용합니다.
