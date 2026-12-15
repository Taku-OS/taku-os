package org.agentos.memory;

import java.util.*;
import java.util.regex.*;

/**
 * Which languages memory's local rules understand, and which language a piece of text is in.
 *
 * A language is supported only when Privacy has sensitive-topic rules for it: SUPPORTED is Privacy.RULES' key set, so adding
 * a language starts with its privacy rules. Proactive and Recall keep their own per-language tables (dates, times,
 * requests, priorities) and StoreTests checks that those cover exactly the supported languages.
 *
 * Text in a language the privacy rules cannot read fails closed: Privacy treats it as sensitive, so it stays out of the user
 * card, the agenda lists and the context a reminder is written from. It is still stored and searchable, like everything else.
 *
 * Detection is by script, and for Latin script by telltale words and letters, since English rules cannot read Spanish or
 * German. Han without kana is Chinese; kana means Japanese. Digits, punctuation and symbols belong to no language.
 *
 * A script without rules counts only when it makes up a real share of the text: a third of its letters, in a run of at
 * least two letters. A name ("Call Владимир tomorrow about the contract") or a symbol written with a letter ("β版", "10μg")
 * does not make the whole text unreadable. Kana counts when there are two or more, or a quarter of the Han and kana
 * letters, so one "の" in Chinese text stays Chinese while "猫の写真" is Japanese.
 */
final class Lang {
 static final Set<String> SUPPORTED=Privacy.RULES.keySet();
 static final Pattern LATIN_WORD=Pattern.compile("\\p{IsLatin}[\\p{IsLatin}'’]*");
 // Common words that are not English words (or are rare in English text), per language. Two of them, or one in a text with
 // no English function word, mark the text as that language. Words that are also English words, names, abbreviations or
 // time marks (COLLIDE: "am", "die", "Mi", "La", "de") never vote.
 static final Map<String,Set<String>> LATIN_WORDS=Map.of(
  "es",Set.of("el","la","los","las","de","del","al","que","por","para","con","una","está","estás","es","muy","pero","como","cómo","qué","mañana","hoy","gracias","hola","sí","también","porque","mi","tu","su","sus","yo","nos","tiene","tengo","tienes","siempre","nosotros","ustedes","ayer","cuando","dónde"),
  "fr",Set.of("le","la","les","de","des","du","au","aux","et","est","une","pour","avec","dans","pas","ne","que","qui","je","il","elle","nous","vous","mon","ma","sur","demain","aujourd'hui","merci","bonjour","oui","très","mais","ce","cette","sont","avez","j'ai"),
  "de",Set.of("der","die","das","und","ist","nicht","ein","eine","mit","für","auf","ich","du","wir","ihr","sie","mein","meine","dein","am","im","zu","von","bei","nach","kommt","morgen","heute","danke","bitte","ja","nein","auch","aber","wie","wo","bin","bist","sind","haben"),
  "pt",Set.of("de","da","do","os","um","uma","não","com","em","no","na","para","você","meu","minha","obrigado","obrigada","amanhã","hoje","sim","também","mas","muito","eu","nós","está","são","tem","isso","esse","essa"),
  "it",Set.of("il","la","gli","de","del","della","che","è","di","per","non","una","con","sono","mio","mia","domani","oggi","grazie","ciao","anche","ma","molto","io","noi","voi","questo","questa"),
  "nl",Set.of("de","het","een","en","van","niet","met","ik","jij","wij","morgen","vandaag","dank","bedankt","ook","maar","zijn","heb","hebt","wat","waar"),
  "id",Set.of("yang","dan","ini","itu","untuk","dengan","tidak","saya","kamu","kami","besok","hari","terima","kasih","juga","ada","sudah","akan","bisa"));
 static final Set<String> ENGLISH=Set.of("the","a","an","and","or","to","of","in","on","at","for","with","is","are","was","were","be","been","it","this","that","you","your","i","me","my","we","our","he","she","they","them","his","her","their","do","does","did","have","has","had","will","can","could","would","should","not","no","yes","what","when","where","who","how","why","from","by","about","tomorrow","today","tonight","please","thanks","let's","lets","just","so","if","but","up","out","get","got");
 static final Set<String> COLLIDE=Set.of("am","die","mi","la","de","do","no","um","per","con","non","est","et","van","met","dan","ada","hari","bin","ma","da","na","em","eu","en","ja","es","tu","su","ne","ce","al","el","mit","le","les","des","du","au","il","di","che","io","yo","pour","pas","mon","elle","sim","os","com","del","mia","ciao","dank","yang","ini","danke","im","von","una");
 // Accented letters English borrows (café, naïve, façade, über); any other accented Latin letter, or ¿ ¡, points elsewhere.
 // Letters in capitalised words are left out: they are mostly names ("Nguyễn Văn Anh birthday Dec 5").
 static final String ENGLISH_ACCENTS="éèêëïîôûçàâäöü";

 /** The languages a text is written in: "zh", "en", another code, or "other" for a script without rules. */
 static Set<String> of(String s){
  Set<String> out=new TreeSet<>();if(s==null||s.isEmpty())return out;
  int han=0,kana=0,latin=0,letters=0,run=0;Character.UnicodeScript last=null;
  Map<String,Integer> others=new HashMap<>(),longest=new HashMap<>();   // scripts without rules: letters, and their longest run
  for(int i=0;i<s.length();){
   int cp=s.codePointAt(i);i+=Character.charCount(cp);
   if(!Character.isLetter(cp)){last=null;run=0;continue;}
   Character.UnicodeScript sc=Character.UnicodeScript.of(cp);
   if(sc==Character.UnicodeScript.COMMON||sc==Character.UnicodeScript.INHERITED)continue;   // e.g. the prolonged sound mark
   letters++;run=sc==last?run+1:1;last=sc;
   switch(sc){
    case HAN:han++;break;
    case HIRAGANA:case KATAKANA:kana++;break;
    case LATIN:latin++;break;
    default:String name=sc==Character.UnicodeScript.HANGUL?"ko":sc.name().toLowerCase(Locale.ROOT);
     others.merge(name,1,Integer::sum);longest.merge(name,run,Math::max);
   }
  }
  if(kana>=2||(kana>0&&kana*4>=han+kana))out.add("ja");else if(han>0)out.add("zh");
  for(Map.Entry<String,Integer> e:others.entrySet())if(e.getValue()*3>=letters&&longest.get(e.getKey())>=2)out.add(e.getKey());
  if(latin>0)out.add(latin(s));
  return out;
 }
 /**
  * English unless another Latin-script language has more telltale words than English has function words (two, or one
  * with no English word beside it), or the text uses accents English does not, outside capitalised words (one with no
  * English word, two otherwise).
  */
 static String latin(String s){
  Map<String,Integer> votes=new HashMap<>();int english=0,accents=0;
  Matcher m=LATIN_WORD.matcher(s);
  while(m.find()){String raw=m.group(),w=raw.toLowerCase(Locale.ROOT).replace('’','\'');if(ENGLISH.contains(w))english++;
   if(!COLLIDE.contains(w))for(Map.Entry<String,Set<String>> e:LATIN_WORDS.entrySet())if(e.getValue().contains(w))votes.merge(e.getKey(),1,Integer::sum);
   if(Character.isUpperCase(raw.codePointAt(0)))continue;
   for(int i=0;i<raw.length();){int cp=raw.codePointAt(i);i+=Character.charCount(cp);
    if(cp>0x7F&&cp<0xFF00&&Character.UnicodeScript.of(cp)==Character.UnicodeScript.LATIN&&ENGLISH_ACCENTS.indexOf(Character.toLowerCase(cp))<0)accents++;}}
  for(int i=0;i<s.length();i++)if(s.charAt(i)=='¿'||s.charAt(i)=='¡')accents++;
  String best=null;int top=0;for(Map.Entry<String,Integer> e:votes.entrySet())if(e.getValue()>top){top=e.getValue();best=e.getKey();}
  if(best!=null&&top>english&&(top>=2||accents>=1||english==0))return best;
  if(accents>=(english==0?1:2))return best!=null?best:"latin";
  return "en";
 }
 /**
  * Whether the privacy rules can read every language in the text. Text with no letters is covered. This decides what the
  * rules may judge, so it fails closed where of() is lenient: beyond the languages of() names, any word of two or more
  * letters in a script without rules makes the text unreadable, however small its share, unless it is a single name
  * (a capitalised word in a cased script: "Владимир", "Σοφία"). "Call Владимир tomorrow" is covered; "Remember у меня
  * ВИЧ, appointment tomorrow" is not, though of() reads it as English. A single letter is a symbol ("β版", "10μg"). A name
  * in a script without capitals ("김민수") cannot be told from words, so such text stays unreadable; a card's person name
  * is judged separately (Privacy.nameLike).
  */
 static boolean covered(String s){return SUPPORTED.containsAll(of(s))&&!unreadableWord(s);}
 /** A word of two or more letters in a script without rules that is not written as a name (see covered). */
 static boolean unreadableWord(String s){
  if(s==null)return false;
  boolean previousName=false;
  for(int i=0;i<s.length();){
   int cp=s.codePointAt(i);Character.UnicodeScript sc=Character.UnicodeScript.of(cp);
   if(!Character.isLetter(cp)||!ruleless(sc)){
    if(!Character.isWhitespace(cp)&&!Character.isSpaceChar(cp))previousName=false;
    i+=Character.charCount(cp);continue;
   }
   // One word: letters of this script, with the combining marks between them (Devanagari vowel signs are marks, not letters).
   int letters=0;boolean title=Character.isUpperCase(cp)||Character.isTitleCase(cp);
   while(i<s.length()){
    int c=s.codePointAt(i);
    if(Character.isLetter(c)&&Character.UnicodeScript.of(c)==sc){if(letters>0&&!Character.isLowerCase(c))title=false;letters++;}
    else if(!mark(c))break;
    i+=Character.charCount(c);
   }
   // One capitalised token can be a name. Do not exempt a whole phrase in title case.
   if(letters>=2&&(!title||previousName))return true;
   previousName=letters>=2;
  }
  return false;
 }
 /** A script the privacy rules have no patterns for (Chinese and Latin-script English do; kana is judged by of()). */
 static boolean ruleless(Character.UnicodeScript sc){
  return sc!=Character.UnicodeScript.HAN&&sc!=Character.UnicodeScript.LATIN&&sc!=Character.UnicodeScript.HIRAGANA
   &&sc!=Character.UnicodeScript.KATAKANA&&sc!=Character.UnicodeScript.COMMON&&sc!=Character.UnicodeScript.INHERITED;
 }
 static boolean mark(int c){int t=Character.getType(c);return t==Character.NON_SPACING_MARK||t==Character.COMBINING_SPACING_MARK||t==Character.ENCLOSING_MARK;}
}
