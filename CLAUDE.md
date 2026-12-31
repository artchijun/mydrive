# 이 저장소에서 일할 때

- 사용자에게 보이는 모든 글은 한국어로: 대답, 작업 중간 보고, 생각(추론) 요약, 표·최종 보고.
- git 커밋 메시지, 릴리스 제목·설명, 코드 주석도 한국어로 (명령어·식별자·파일 이름은 그대로).
- 도구 호출 설명(description)도 한국어로.

# PC 에 설치·실행할 때

- Mydrive.exe 와 설치 파일은 Claude 가 띄운 셸에서 바로 켜지 않음. Claude 앱(격리된 앱)의 제약을 물려받아 `AppData\Local\Mydrive` 안의 탐색기 등록이 0x80070001 로 거절되고 `탐색기.old-…` 폴더가 쌓임 (2026-12-31 확인).
- Windows 가 직접 켜게 함:
  `Invoke-CimMethod Win32_Process Create -Arguments @{CommandLine='"<설치 파일 또는 Mydrive.exe 전체 경로>" /quiet /tray'}` (Mydrive.exe 를 바로 켤 때는 `--tray`)
- 켠 뒤 `mydrive.log` 에 '탐색기 등록 실패'가 없는지 확인.
