package app.application.filter;

import app.core.data.elapsed.Elapsed;
import app.core.data.elapsed.ElapsedStartAt;
import app.domain.profanity.ProfanityRepository;
import app.domain.profanity.ProfanityWord;
import app.domain.profanity.constant.isUsedType;
import app.dto.response.FilterResponse;
import app.dto.response.FilterWord;
import jakarta.annotation.PostConstruct;
import java.time.LocalDateTime;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.ahocorasick.trie.Emit;
import org.ahocorasick.trie.Trie;
import org.springframework.stereotype.Service;

@Slf4j
@Service
@RequiredArgsConstructor
public class NormalProfanityFilter implements ProfanityFilter, AhocorasickFilter {
  private static volatile Trie trie;
  private final ProfanityRepository profanityRepository;
  private Set<String> collect = new HashSet<>();

  @PostConstruct
  public void postConstruct() {
    synchronizeProfanityTrie();
  }

  @Override
  public boolean synchronizeProfanityTrie() {
    ElapsedStartAt start = ElapsedStartAt.now();
    // is_used = 'N' 단어는 관리자가 비활성화한 단어이므로 매칭 대상에서 제외한다.
    Set<String> newWords =
        profanityRepository.findAllByIsUsed(isUsedType.Y).stream()
            .map(ProfanityWord::getWord)
            .collect(Collectors.toSet());
    Trie newTrie = Trie.builder().ignoreOverlaps().ignoreCase().addKeywords(newWords).build();

    boolean changed = !newWords.equals(this.collect);

    // 원자적 재할당
    this.collect = newWords;
    trie = newTrie;

    log.info(
        "[AhocorasickFilter] 비속어 자료 로딩 완료 {}개 변경여부={} (지연 시간 : {}ms)",
        collect.size(),
        changed,
        Elapsed.end(start));
    return changed;
  }

  @Override
  public List<?> getProfanityTrieList() {
    log.debug("[AhocorasickFilter] 비속어 자료 목록 조회 : {}", LocalDateTime.now());
    return collect.stream().toList();
  }

  @Override
  public Boolean containsProfanity(String text) {
    return !trie.parseText(text).isEmpty();
  }

  @Override
  public FilterResponse allMatched(String text) {
    return allMatched(text, Set.of());
  }

  @Override
  public FilterResponse allMatched(String text, Set<String> allowedWords) {
    log.debug("[NormalProfanityFilter] 전체 비속어 필터링 시작");

    if (text == null || text.isBlank())
      return FilterResponse.create(text, new HashSet<>(), Elapsed.end(ElapsedStartAt.now()));

    ElapsedStartAt start = ElapsedStartAt.now();

    ProfanityText.Cleaned cleaned = ProfanityText.cleanWithOffsets(text);
    String lower = cleaned.text().toLowerCase(java.util.Locale.ROOT);
    Set<FilterWord> filterWords = new HashSet<>();

    for (Emit emit : trie.parseText(cleaned.text())) {
      if (isAllowed(emit, allowedWords, lower, emit.getStart(), emit.getEnd())) continue;
      filterWords.add(toFilterWord(text, cleaned, emit));
    }
    filterWords.addAll(spacedMatches(text, cleaned, allowedWords));

    Elapsed elapsed = Elapsed.end(start);
    log.debug("[NormalProfanityFilter] 전체 비속어 필터링 완료 (지연 시간 : {})", elapsed);
    return FilterResponse.create(text, filterWords, elapsed);
  }

  @Override
  public FilterWord firstMatched(String text) {
    return firstMatched(text, Set.of());
  }

  /** 첫 검출이 허용 단어이면 그 뒤의 검출을 찾아야 하므로 전체를 훑습니다. 결과를 뒤에서 걸러 내면 허용 단어 뒤에 있는 실제 비속어를 놓칩니다. */
  @Override
  public FilterWord firstMatched(String text, Set<String> allowedWords) {
    return allMatched(text, allowedWords).filterWords().stream()
        .min(
            java.util.Comparator.comparingInt(FilterWord::startIndex)
                .thenComparingInt(FilterWord::endIndex))
        .orElse(FilterWord.empty());
  }

  /** 검출 구간을 원문 위치로 옮깁니다. 사이에 끼운 기호(`바-보`)는 원문 조각에 그대로 포함됩니다. */
  private static FilterWord toFilterWord(String text, ProfanityText.Cleaned cleaned, Emit emit) {
    int startPos = cleaned.originalStart(emit.getStart());
    int endPos = cleaned.originalEnd(emit.getEnd());
    return FilterWord.create(text.substring(startPos, endPos), startPos, endPos);
  }

  private static boolean isAllowed(
      Emit emit, Set<String> allowedWords, String normalizedText, int start, int end) {
    if (allowedWords == null || allowedWords.isEmpty()) return false;
    if (allowedWords.contains(ProfanityText.comparisonKey(emit.getKeyword()))) return true;
    String lower = normalizedText;
    for (String allowed : allowedWords) {
      if (allowed == null || allowed.isEmpty()) continue;
      int from = Math.max(0, end - allowed.length() + 1);
      int at = lower.indexOf(allowed, from);
      if (at >= 0 && at <= start && at + allowed.length() > end) return true;
    }
    return false;
  }

  private static final java.util.regex.Pattern SPACED_HANGUL =
      java.util.regex.Pattern.compile(
          "(?<![가-힣a-zA-Z])(?:[가-힣][ \\t]+(?=[가-힣](?![가-힣a-zA-Z])))++[가-힣](?![가-힣a-zA-Z])");

  private Set<FilterWord> spacedMatches(
      String text, ProfanityText.Cleaned cleaned, Set<String> allowedWords) {
    Set<FilterWord> matches = new HashSet<>();
    String lower = cleaned.text().toLowerCase(java.util.Locale.ROOT);
    java.util.regex.Matcher runs = SPACED_HANGUL.matcher(cleaned.text());
    while (runs.find()) {
      StringBuilder compact = new StringBuilder();
      java.util.List<Integer> positions = new java.util.ArrayList<>();
      for (int i = runs.start(); i < runs.end(); i++) {
        char c = cleaned.text().charAt(i);
        if (c < '가' || c > '힣') continue;
        compact.append(c);
        positions.add(i);
      }
      for (Emit emit : trie.parseText(compact.toString())) {
        int start = positions.get(emit.getStart());
        int end = positions.get(emit.getEnd());
        if (isAllowed(emit, allowedWords, lower, start, end)) continue;
        int originalStart = cleaned.originalStart(start);
        int originalEnd = cleaned.originalEnd(end);
        matches.add(
            FilterWord.create(
                text.substring(originalStart, originalEnd), originalStart, originalEnd));
      }
    }
    return matches;
  }
}
