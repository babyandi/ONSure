# Tego 잔여 브랜치 통합 기록

## 목적

PR #98 병합 뒤 `main` 밖에 남아 있던 ONSure 계보를 Tego 기준선에 정리한다. 유효한
자료와 기능은 현행 구조에 반영하고, 오래된 구조나 실행 전용 전달 계보는 커밋 이력만
보존한다. 이 기록은 FinalLock, Production GO 또는 Commercial GO를 주장하지 않는다.

## 반영 결정

| 잔여 계보 | 처리 | 근거 |
| --- | --- | --- |
| `chore/disable-github-actions-20260728` | Git 거버넌스 문서 반영 | 실제 저장소 운영과 동일하게 로컬 source-bound gate를 검증 권위로 명시한다. |
| `evidence/hda22-materialized-fdc01ebc` | HDA 승인 자료 3개 반영 | DD 및 P1 결정의 외부 승인 출처와 receipt population manifest를 보존한다. |
| `onsure/improve-web-springboot-workbench-20260828` | 세션 조회 기능을 현행 `apps/onsure-web`에 이식하고 구형 모듈 계보만 보존 | Catalog 조회와 Web 상태는 현행 Enterprise Web이 이미 대체한다. `SessionLedger` 조회만 누락되어 인증된 `/api/web/v1/sessions`로 이식한다. |
| `remediation/onsure-all-noncodespace-p0-p1-20260726` | 트리 변경 없이 계보 보존 | `io.onsure` 구형 namespace와 초기 Maven 구조를 다시 합치면 현행 `kr.co.oruda.onsure` 구조를 퇴행시킨다. 이후 구현이 대체한 과거 remediation 계보다. |
| `delivery/onsure-17611d80b711-wave-a-0a2f9ec5f87f` | unrelated delivery commit 계보 보존 | 단일 sealed transport envelope로 구성된 실행 전달 브랜치이며 런타임 소스가 아니다. |
| `delivery/onsure-17611d80b711-wave-b-4df2ada9e52f` | unrelated delivery commit 계보 보존 | 단일 sealed transport envelope로 구성된 실행 전달 브랜치이며 런타임 소스가 아니다. |

## 로컬 Wave-B 산출물

기존 작업공간의 다음 파일은 공개 Git 저장소에 추가하지 않는다. 암호화/봉인된 실행
전달 산출물이므로 저장소 밖 operator-local archive로 이동해 보존한다.

| 파일 | 크기 | SHA-256 |
| --- | ---: | --- |
| `onsure-17611d80b711-wave-b-result.tar.cms.der` | 113229 | `b948b6f921970770d5678d1c8e1c3baf819f4b21619a552941c5ce27518986f8` |
| `onsure-17611d80b711-wave-b-sealed-input.tar.gz` | 307268 | `ee4d8b99697c58f570121d973a3e3a241a99e77051cb5f67f5fcc77079cceb30` |

`onsure-17611d80b711-wave-b-result.tar.cms.der.sha256`는 위 CMS digest를 확인하는 동반
파일이다. `.fake` ignore 항목은 AutoPilot 임시 overlay 흔적이므로 제품 기준선에 반영하지
않는다.

## 호환성 및 권위 경계

- 사용자 노출 브랜드는 Tego다.
- `ONSURE_*`, 계약 ID, Java/Maven namespace는 기존 자동화 및 증거 검증 호환성을 위해 유지한다.
- Web 세션 API는 명시적인 `ONSURE_SESSION_LEDGER_ROOT`와 `ONSURE_SESSION_USER_ID`가 모두
  없으면 `NOT_AVAILABLE`로 닫힌다.
- 세션 user ID, ledger 경로, credential은 응답에 포함하지 않는다.
- 손상된 hash chain은 정상 세션으로 반환하지 않는다.
