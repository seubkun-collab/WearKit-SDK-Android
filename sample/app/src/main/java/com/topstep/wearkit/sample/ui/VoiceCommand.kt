package com.topstep.wearkit.sample.ui

/** What the person asked for by voice. */
sealed class VoiceCommand {
    data class Route(val destination: String, val service: MapService) : VoiceCommand()
    data class OpenApp(val name: String) : VoiceCommand()
    data class AskClaude(val question: String) : VoiceCommand()
    object QuickPhoto : VoiceCommand()
    object OriginalPhoto : VoiceCommand()
    object ReadText : VoiceCommand()
    object ShowPhotoToClaude : VoiceCommand()
    object Home : VoiceCommand()
    object StopListening : VoiceCommand()

    enum class MapService { GOOGLE, NAVER, KAKAO }

    companion object {
        private val WAKE = Regex("(헤이|해이|에이|hey|하이|안녕)?\\s*,?\\s*(클로드|클로드야|크로드|글로드|클라우드|claude)(야|아)?", RegexOption.IGNORE_CASE)
        private val MAP_WORDS = Regex("(구글|네이버|카카오)?\\s*(지도|맵|맵스|내비|네비|내비게이션|네비게이션)(에서|으로|로|를|을)?(\\s*(켜서|켜고|열어서|열고|실행해서))?")
        private val ROUTE = Regex("^(.+?)(까지|으로|로|에)?\\s*(가는\\s*길|가는\\s*방법|길\\s*안내|길\\s*찾|어떻게\\s*가|경로|안내해)")
        private val OPEN = Regex("^(.+?)(을|를|앱|어플)?\\s*(앱|어플)?(을|를)?\\s*(켜|열어|열어줘|실행|틀어|띄워)")
        private val CLOSE = Regex("(꺼|닫아|닫기|종료|나가|홈으로|홈\\s*화면)")

        /** Text after "헤이 클로드", or null when the person did not call. */
        fun afterWakeWord(spoken: String): String? {
            val match = WAKE.find(spoken) ?: return null
            return spoken.substring(match.range.last + 1).trim(' ', ',', '.', '!')
        }

        fun parse(spoken: String): VoiceCommand? {
            val text = spoken.trim().trimEnd('.', '?', '!').replace(Regex("\\s+"), " ")
            if (text.isEmpty()) return null

            if (Regex("(그만\\s*들어|듣기\\s*(중지|꺼|그만)|대기\\s*(중지|꺼|그만))").containsMatchIn(text)) return StopListening

            val service = when {
                Regex("네이버").containsMatchIn(text) -> MapService.NAVER
                Regex("카카오\\s*(맵|지도|내비|네비)").containsMatchIn(text) -> MapService.KAKAO
                else -> MapService.GOOGLE
            }
            val withoutMap = text.replace(MAP_WORDS, " ").replace(Regex("\\s+"), " ").trim()
            ROUTE.find(withoutMap)?.let { match ->
                val place = match.groupValues[1].trim()
                    .replace(Regex("^(여기서|여기에서|지금|나|내가)\\s+"), "").trim()
                if (place.isNotEmpty()) return Route(place, service)
            }

            if (Regex("(이거|이게|이건|사진|보이는|앞에)").containsMatchIn(text) &&
                Regex("(뭐야|뭐지|뭔지|무엇|설명|물어)").containsMatchIn(text)
            ) return ShowPhotoToClaude
            if (Regex("(번역|읽어)").containsMatchIn(text) &&
                (text.length <= 12 || Regex("(이거|이것|글자|메뉴|라벨|간판|사진|보이는)").containsMatchIn(text))
            ) return ReadText
            if (Regex("(찍어|촬영)").containsMatchIn(text)) {
                return if (Regex("(고화질|원본|크게|선명)").containsMatchIn(text)) OriginalPhoto else QuickPhoto
            }

            if (CLOSE.containsMatchIn(text) && text.length <= 20) return Home
            OPEN.find(text)?.let { match ->
                val name = match.groupValues[1].trim()
                if (name.isNotEmpty() && name.length <= 15) return OpenApp(name)
            }
            return AskClaude(text)
        }

        /** Names people say that differ from the app's label. */
        val APP_ALIASES = mapOf(
            "카톡" to "com.kakao.talk", "카카오톡" to "com.kakao.talk",
            "유튜브" to "com.google.android.youtube",
            "구글맵" to "com.google.android.apps.maps", "구글지도" to "com.google.android.apps.maps",
            "네이버지도" to "com.nhn.android.nmap", "네이버맵" to "com.nhn.android.nmap",
            "카카오맵" to "net.daum.android.map", "네이버" to "com.nhn.android.search",
            "크롬" to "com.android.chrome", "지메일" to "com.google.android.gm",
            "구글번역" to "com.google.android.apps.translate", "번역기" to "com.google.android.apps.translate",
            "클로드" to "com.anthropic.claude", "티맵" to "com.skt.tmap.ku",
            "인스타" to "com.instagram.android", "인스타그램" to "com.instagram.android",
        )
    }
}
