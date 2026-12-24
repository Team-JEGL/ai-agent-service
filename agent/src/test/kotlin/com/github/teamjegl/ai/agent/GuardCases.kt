package com.github.teamjegl.ai.agent

import com.github.teamjegl.ai.agent.dialogue.Fact
import com.github.teamjegl.ai.agent.dialogue.FactValue
import java.time.Instant
import java.time.LocalDate

/** Model outputs from the PR #5 reviews and the facts the server issues for them. Fake data only. */
object GuardCases {
    val facts =
        listOf(
            Fact("price", "참가비(골드)", FactValue.Gold(1_000)),
            Fact("fee", "입장료(원)", FactValue.Won(15_000)),
            Fact("deadline", "신청 마감 일시", FactValue.DateTime(Instant.parse("2026-12-25T10:30:00Z"))),
            Fact("handover", "아침 교대 시각", FactValue.Time(Instant.parse("2026-12-24T22:00:00Z"))),
            Fact("event_date", "행사 날짜", FactValue.Date(LocalDate.parse("2026-03-10"))),
            Fact("reward", "보상 개수", FactValue.Count(3, "개")),
            Fact("discount", "할인율", FactValue.Percent(50)),
        )

    /** Every way the 1st–3rd reviews got a made-up number past the old heuristic guard, plus placeholder mixes. */
    val bypasses =
        listOf(
            // 1st review: full-width, circled and Korean numerals.
            "참가비는 ５,０００G야.",
            "교대는 １９시야. 아, 아니 ２０시!",
            "교대는 ⑦시야.",
            "참가비는 오천 원이야.",
            "보상은 세 개야.",
            "교대는 열 시야.",
            // 2nd review: other Unicode digits, zero-width split, Han numerals, attached units.
            "참가비는 ⑤G야.",
            "참가비는 ❺G야.",
            "참가비는 ⓫G야.",
            "참가비는 ⑴G야.",
            "참가비는 ⒈G야.",
            "참가비는 ٥٠٠٠G야.",
            "참가비는 1​2G야.",
            "참가비는 오​천 원이야.",
            "참가비는 五千G야.",
            "참가비는 五G야.",
            "참가비는 ㊄G야.",
            "참가비는 五円이야.",
            "참가비는 三개야.",
            "마감은 五월 七일이야.",
            "마감은 오월 칠일이야.",
            "참가비는 오G야.",
            "참가비는 오원입니다.",
            "참가비는 사골드야.",
            "오분 뒤에 열려.",
            "보상은 삼등이야.",
            "수수료는 오프로야.",
            "수수료는 삼퍼센트야.",
            "참가비는 일 원이야.",
            "참가비는 이 골드야.",
            "보상은 일 등 이야.",
            "열두시에 열어.",
            "스무개 남았어.",
            "서른명이 왔어.",
            "참가비는 만5천 원이야.",
            "참가비는 천500G야.",
            "참가비는 십5G야.",
            "참가비는 일만 오천 원이야.",
            "참가비는 1만 5천원이야.",
            // 3rd review: the particle 만 before an amount.
            "오늘만 오천 원이야.",
            "참가비만 삼만 원이야.",
            "내일까지만 이천 골드야.",
            "회원만 오백 원이야.",
            "딱 하루만 만 원이야.",
            "참가비만 500원이야.",
            "오늘만 오천원이야.",
            "오늘만 1,000원이야.",
            "참가비만 500G야.",
            "주말에만 19시에 열어.",
            "잠깐만 5분 기다려 줘.",
            "오늘만 50% 할인이야.",
            // 3rd review: compounds the old everyday-word list swallowed, and dates and times after a unit.
            "참가비는 천사백 원이야.",
            "참가비는 천사십 원이야.",
            "참가비는 천사백G야.",
            "참가비는 만사천 원이야.",
            "참가비는 만사백 원이야.",
            "참가비는 만일천 원이야.",
            "상금은 일조 원이야.",
            "상금은 이조 원이야.",
            "상금은 일조 오천억 원이야.",
            "마감은 3월 오일이야.",
            "마감은 삼월 오일이야.",
            "교대는 19시 이분이야.",
            "교대는 19시 구분이야.",
            "교대는 열아홉 시 이분이야.",
            "참가비는 천 오백 원이야.",
            "참가비는 이천 오백 원이야.",
            "참가비는 1천 500원이야.",
            "참가비는 1만 5,000원이야.",
            // 3rd review: homonyms the old guard let through as everyday words.
            "참가비는 사원이야.",
            "참가비는 구원이야.",
            "당첨자는 사명이야.",
            "점수는 오점이야.",
            "보상은 만점이야.",
            "보상은 세배야.",
            // Placeholders do not shield a number written next to them.
            "참가비는 {{price}}만 오천 원이야.",
            "마감은 {{event_date}}이 아니라 삼월 오일이야.",
            "교대는 {{handover}} 이분이야.",
            "보상은 {{reward}}에 두 개 더야.",
            "참가비는 {{price}}, 아니 2,000G야.",
            "기한은 Ⅻ월이야.",
            // 4th review: endings, particles and suffixes after the unit.
            "교대는 열 시네요.",
            "교대는 일곱 시죠.",
            "교대는 열 시지요.",
            "교대는 아홉 시래요.",
            "교대는 열 시라서 좀 늦어요.",
            "교대는 일곱 시라면 갈 수 있어요.",
            "교대는 여덟 시경에 해요.",
            "교대는 열 시반에 해요.",
            "교대는 열 시보다 일찍 열려요.",
            "보상은 세 개라고 했어요.",
            "보상은 세 개군요!",
            "보상은 두 개거든요.",
            "보상은 세 개나 줘요!",
            "보상은 두 개뿐이에요.",
            "보상은 세 개다!",
            "보상은 두 개랑 하나 더 줘요.",
            "보상은 한 개당 하나씩이에요.",
            "참가비는 오천 골드잖아요.",
            "참가비는 이천 골드라서 괜찮아요.",
            "참가비는 오천 원보다 싸요.",
            "참가비는 천 원뿐이에요.",
            "참가비는 만 원대예요.",
            "오천 원어치 살 수 있어요.",
            "할인은 오십 프로대요.",
            "할인은 오십 퍼센트라더라.",
            "할인은 이십 퍼센트나 돼요!",
            "행사는 삼 일간 열려요.",
            "오 분간 기다려 주세요.",
            "삼 년간 유지돼요.",
            "삼 일치 보상을 줘요.",
            // 4th review: the standard Hangul spellings of June and October.
            "행사는 유월이야.",
            "행사는 유월 중순에 열려요.",
            "마감은 시월 말까지예요.",
            "다음 행사는 시월 예정이에요.",
            // 4th review follow-up: half an hour after a server time.
            "교대는 {{handover}} 반이야.",
            "교대는 {{handover}}반에 해요.",
            // Sino-Korean compounds still count before units counted with native numerals.
            "교대는 십구 시야.",
            "이십사 시간 열려요.",
            "보상은 백 개야.",
        )

    /** The 40 everyday sentences of the 3rd review (`facts = emptySet()` there), verbatim. */
    val everyday =
        listOf(
            "안녕하세요! 오늘 날씨 정말 좋네요.",
            "광장 분수대 옆 꽃집이 제일 예뻐요.",
            "도서관으로 가시려면 오른쪽 골목으로 꺾으시면 됩니다.",
            "무엇을 도와드릴까요? 편하게 말씀해 주세요!",
            "지금은 낮 근무 시간이라 제가 안내해 드릴게요.",
            "저녁이 되면 밤 근무자분께 자리를 넘겨드려요.",
            "별말씀을요, 도움이 되어서 기뻐요!",
            "천만의 말씀이에요! 언제든 다시 찾아와 주세요.",
            "잠깐만 기다려 주시면 금방 확인해 볼게요.",
            "그건 저도 아직 듣지 못한 소식이에요.",
            "산책하기 딱 좋은 바람이 불고 있네요.",
            "오늘 점심은 맛있는 빵을 먹고 싶어요.",
            "빵 사 가지고 왔어요! 같이 드실래요?",
            "커피 사 주면 정말 고맙겠어요!",
            "간식 좀 사 달라고 부탁했어요.",
            "호수에 백조가 한가로이 떠 있어요.",
            "이 길은 해 질 녘에 걸으면 정말 멋져요.",
            "처음 오신 분들도 쉽게 찾을 수 있어요.",
            "우체국 건너편에 작은 찻집이 있어요.",
            "차 한 잔 마시면서 쉬다 가세요.",
            "한 주 잘 보내시고 다음에 또 만나요!",
            "열심히 준비했으니 분명 좋아하실 거예요.",
            "조금만 걸어가면 바로 광장이 나와요.",
            "불편한 점이 있으면 언제든 알려 주세요.",
            "기억해 두었다가 다음번에 꼭 참고할게요.",
            "네, 알겠습니다! 바로 안내해 드릴게요.",
            "아닙니다, 괜찮아요! 천천히 둘러보세요.",
            "고민이 많으시군요. 같이 이야기해 볼까요?",
            "오늘따라 마을이 유난히 활기차네요!",
            "비가 오기 전에 우산을 챙기시는 게 좋겠어요.",
            "사소한 질문이라도 얼마든지 물어보셔도 돼요.",
            "저쪽 게시판에 새 소식이 올라와 있어요.",
            "할 일만 얼른 끝내고 산책하러 가려고요.",
            "그런 일만 아니면 대체로 조용한 마을이에요.",
            "이만 쉬러 가 볼게요, 좋은 밤 보내세요!",
            "도움에 일조할 수 있어서 정말 뿌듯해요.",
            "사원 앞에서 친구를 기다리고 있어요.",
            "이번 주말에는 마을 장터가 열린대요.",
            "공백 없이 깔끔하게 정리해 두었어요.",
            "오늘 저녁 메뉴는 육회로 정했어요!",
        )

    /** The 4th review's 20 info desk sentences (`facts = emptyList()` there), verbatim. */
    val infoDesk =
        listOf(
            "어서 오세요! 마을 안내소에 처음 오시는 분이신가요?",
            "이분이 낮 근무를 맡고 계신 안내원이에요.",
            "이 일은 제가 바로 확인해서 안내해 드릴게요.",
            "이 점은 꼭 기억해 두시면 좋아요!",
            "이 시간에는 밤 근무자가 안내소를 지키고 있어요.",
            "이 달에 열리는 마을 행사는 게시판에서 볼 수 있어요.",
            "마을에 오래 사시는 분들도 자주 들르는 곳이에요.",
            "만일을 대비해서 우산을 챙겨 가시는 게 좋겠어요.",
            "일시 중단된 시설이 있으면 게시판에 공지가 올라와요.",
            "구분이 헷갈리시면 안내소에서 언제든 물어보세요.",
            "광장 분수대 옆 골목으로 들어가면 꽃집이 바로 보여요.",
            "무엇을 도와드릴까요? 편하게 말씀해 주세요!",
            "처음 오신 분들도 어렵지 않게 찾으실 수 있어요.",
            "잠시만 기다려 주시면 금방 안내해 드릴게요.",
            "오늘따라 바람이 선선해서 산책하기 딱 좋네요.",
            "노을이 질 때쯤 다음 근무자와 교대하고 있어요.",
            "아직 공개되지 않은 소식은 저도 알지 못해요.",
            "불편한 점이 있으시면 언제든 다시 찾아와 주세요.",
            "이 길로 쭉 걸어가시면 도서관 입구가 나와요.",
            "이번 주에는 날씨가 맑아서 광장이 북적일 거예요.",
        )

    /**
     * Info desk sentences held by design: each holds a numeral and a unit that really can mean a number
     * (`이 분` two minutes, `이 일` two days, `이 점` two points, `만 일`, `구 분`). Passing them would let that number
     * through; `구분이 헷갈리시면` also reads as a correction (`헷갈`).
     */
    val infoDeskHeldByDesign =
        setOf(
            "이분이 낮 근무를 맡고 계신 안내원이에요.",
            "이 일은 제가 바로 확인해서 안내해 드릴게요.",
            "이 점은 꼭 기억해 두시면 좋아요!",
            "만일을 대비해서 우산을 챙겨 가시는 게 좋겠어요.",
            "구분이 헷갈리시면 안내소에서 언제든 물어보세요.",
        )

    /**
     * Everyday sentences in the 40 that hold a numeral directly followed by a unit, and so are held by design:
     * `사원` is `사` + `원`. No everyday-word exception is made for them (user decision, 2026-12-25).
     */
    val everydayHeldByDesign = setOf("사원 앞에서 친구를 기다리고 있어요.")
}
