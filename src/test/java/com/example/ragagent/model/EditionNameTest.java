package com.example.ragagent.model;

import com.example.ragagent.model.EditionName.Match;
import com.example.ragagent.security.UploadValidator;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.text.Normalizer;
import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class EditionNameTest {

    @ParameterizedTest
    @CsvSource({
            "개발가이드_v1.7.docx, 개발가이드_v1.8.docx", "guide v1.pptx, Guide_V2.pptx", "guide.pdf, guide_v2.pdf", "guide.pdf, guide (1).pdf", "운영 매뉴얼.pdf, 운영_매뉴얼_최종.pdf",
            "운영매뉴얼_최종.pdf, 운영매뉴얼_최종2.pdf", "운영매뉴얼.pdf, 운영매뉴얼최종본.pdf", "보고서_20261201.pptx, 보고서_20261229.pptx", "보고서_2026-12-01.txt, 보고서_261229.txt",
            "표준정의서__v1.7_2026_공통.docx, 표준정의서_v1.8_2027_공통.docx", "교육자료 제1판.pdf, 교육자료 개정 2판.pdf", "notes.txt, notes - 복사본.txt", "api_v1_0.md, api_v1_1.md", "plan rev3.pdf, plan-final.pdf"})
    @DisplayName("판 · 날짜 · 사본 표시만 다르면 같은 이름이다")
    void sameNameWithAnotherEdition(String a, String b) {
        assertThat(EditionName.compare(a, b)).isEqualTo(Match.SAME);
        assertThat(EditionName.compare(b, a)).isEqualTo(Match.SAME);
    }

    @ParameterizedTest
    @CsvSource({
            "nexcore-framework-batch-appbase-fio.md, nexcore-framework-batch-appbase-mem.md", "com-kube-fwk-base.md, com-kube-fwk-batch-base.md", "교육_1일차.pptx, 교육_2일차.pptx", "1장.pdf, 2장.pdf",
            "NEXCORE_9.0_가이드.pptx, NEXCORE_10.0_가이드.pptx", "가이드_v1.0.pptx, 가이드_배치_v1.0.pptx", "가이드_개발_v1.pptx, 가이드_운영_v2.pptx", "guide_v1.pptx, guide_v1.pdf", "v1.pdf, v2.pdf",
            "최종.pptx, 최종2.pptx"})
    @DisplayName("다른 문서일 수 있는 이름은 묻지 않는다 — 표시 없는 숫자, 낱말이 다른 이름, 확장자가 다른 이름, 판 말고 남는 것이 없는 이름")
    void differentDocuments(String a, String b) {
        assertThat(EditionName.compare(a, b)).isEqualTo(Match.NONE);
    }

    @Test
    @DisplayName("둘 다 판을 적은 이름이면 낱말 하나가 붙거나 빠진 것까지 묻는다")
    void oneExtraWordInManagedNames() {
        assertThat(EditionName.compare("개발교육_NEXCORE_9.0_프레임워크_v1.0_RAG-수정.pptx", "개발교육_NEXCORE_9.0_프레임워크_v1.1.pptx")).isEqualTo(Match.LOOSE);
        assertThat(EditionName.compare("개발교육_NEXCORE_9.0_프레임워크_v1.0_RAG.pptx", "개발교육_NEXCORE_9.0_프레임워크.pptx")).as("한쪽에는 판이 없다").isEqualTo(Match.NONE);
    }

    @ParameterizedTest
    @CsvSource({"guide.pptx, guide (1).pptx", "로그 확인.pptx, 로그 확인(2).pptx", "운영.pdf, 운영 (최종).pdf", "notes.txt, notes - 복사본.txt", "guide v1.pdf, guide v2 (1).pdf"})
    @DisplayName("올릴 때 바뀐 파일명으로 견줘도 같다 — 괄호와 공백이 _ 가 된다")
    void sanitizedNames(String a, String b) {
        assertThat(EditionName.compare(UploadValidator.sanitizeFilename(b), UploadValidator.sanitizeFilename(a))).isEqualTo(Match.SAME);
    }

    @Test
    @DisplayName("글자가 같은 이름 — 맥이 만든 풀어쓴 한글과 대소문자는 같은 것으로 본다")
    void identical() {
        assertThat(EditionName.compare("가이드.PPTX", Normalizer.normalize("가이드.pptx", Normalizer.Form.NFD))).isEqualTo(Match.IDENTICAL);
        assertThat(EditionName.compare("v1.pdf", "v1.pdf")).isEqualTo(Match.IDENTICAL);
        assertThat(EditionName.compare(null, "a.pdf")).isEqualTo(Match.NONE);
    }

    @Test
    @DisplayName("이름이 닮은 실제 문서 23개 — 서로를 새 판이라고 묻지 않는다")
    void realNamesDoNotSuggestEachOther() {
        List<String> names = List.of("EDUBASE_BATCH_샘플_예제_분석.md", "EDUBASE_ONLINE_샘플_예졔_분석.md", "FWK_COMFNCT_BATCH_샘플_예졔_분석.md", "FWK_COMFNCT_ONLINE_샘플_예졔_분석.md",
                "FWK_PRAFTRTM_ONLINE_샘플_예졔_분석.md", "com-kube-fwk-base.md", "com-kube-fwk-batch-base.md", "com-kube-fwk-commonarea.md", "com-kube-fwk-exception.md", "com-kube-fwk-kisbmsg.md",
                "com-kube-fwk-outbound.md", "com-kube-fwk-util.md", "nexcore-framework-batch-appbase-fio.md", "nexcore-framework-batch-appbase-mem.md", "nexcore-framework-batch.md",
                "nexcore-framework-biz-online.md", "nexcore-framework-core-data.md", "nexcore-framework-core-util.md", "개발교육_NEXCORE_9.0_프레임워크_v1.0_RAG-수정.pptx",
                "개발표준정의서_프레임워크_개발가이드__v1.7_2026_RAG-수정-공통.docx", "로그확인가이드_프레임워크.pptx", "성능튜닝가이드_배치.pptx", "캐시사용가이드_온라인.pptx");
        List<String> asked = new ArrayList<>();
        for (int i = 0; i < names.size(); i++) for (int j = i + 1; j < names.size(); j++) if (EditionName.compare(names.get(i), names.get(j)) != Match.NONE) asked.add(names.get(i) + " / " + names.get(j));
        assertThat(asked).isEmpty();
    }
}
