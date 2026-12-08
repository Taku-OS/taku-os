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
 * A script counts when it is the main one, or has two or more letters and at least 30% of them, so a name or symbol in
 * another script does not make the text unsupported. A Latin-script language other than English needs two telltale
 * words, or one with an accent English does not use, or one in three or more words with no English word. Words it
 * shares with English or times (SHARED) count only in pairs, in three or more words with no English word.
 */
final class Lang {
 static final Set<String> SUPPORTED=Privacy.RULES.keySet();
 static final Pattern LATIN_WORD=Pattern.compile("\\p{IsLatin}[\\p{IsLatin}'’]*");
 // Common words that are not English words (or are rare in English text), per language. Two of them, or one in a text with
 // no English function word, mark the text as that language.
 static final Map<String,Set<String>> LATIN_WORDS=Map.of(
  "es",Set.of("el","la","los","las","de","del","al","que","por","para","con","una","está","estás","es","muy","pero","como","cómo","qué","mañana","hoy","gracias","hola","sí","también","porque","mi","tu","su","sus","yo","nos","tiene","tengo","tienes","siempre","nosotros","ustedes","ayer","cuando","dónde"),
  "fr",Set.of("le","la","les","de","des","du","au","aux","et","est","une","pour","avec","dans","pas","ne","que","qui","je","il","elle","nous","vous","mon","ma","sur","demain","aujourd'hui","merci","bonjour","oui","très","mais","ce","cette","sont","avez","j'ai"),
  "de",Set.of("der","die","das","und","ist","nicht","ein","eine","mit","für","auf","ich","du","wir","ihr","sie","mein","meine","dein","am","im","zu","von","bei","nach","kommt","morgen","heute","danke","bitte","ja","nein","auch","aber","wie","wo","bin","bist","sind","haben"),
  "pt",Set.of("de","da","do","os","um","uma","não","com","em","no","na","para","você","meu","minha","obrigado","obrigada","amanhã","hoje","sim","também","mas","muito","eu","nós","está","são","tem","isso","esse","essa"),
  "it",Set.of("il","la","gli","de","del","della","che","è","di","per","non","una","con","sono","mio","mia","domani","oggi","grazie","ciao","anche","ma","molto","io","noi","voi","questo","questa"),
  "nl",Set.of("de","het","een","en","van","niet","met","ik","jij","wij","morgen","vandaag","dank","bedankt","ook","maar","zijn","heb","hebt","wat","waar"),
  "id",Set.of("yang","dan","ini","itu","untuk","dengan","tidak","saya","kamu","kami","besok","hari","terima","kasih","juga","ada","sudah","akan","bisa"));
 /** Words in LATIN_WORDS that also read as English words, names or times; they never mark another language. */
 static final Set<String> SHARED=Set.of("am","die","mi","la","de","do","no","um","per","non","van","met","con","pour","mon","ma","des","les","el","al","sus","yo","dan","ada","hari","yang","io","di","et","pas","elle","bin","im","son","ja","wo","da","na","em","il","ne","est","sur","tu","su","au","du","le","ce");
 static final Set<String> ENGLISH=Set.of("the","a","an","and","or","to","of","in","on","at","for","with","is","are","was","were","be","been","it","this","that","you","your","i","me","my","we","our","he","she","they","them","his","her","their","do","does","did","have","has","had","will","can","could","would","should","not","no","yes","what","when","where","who","how","why","from","by","about","tomorrow","today","tonight","please","thanks","let's","lets","just","so","if","but","up","out","get","got");
 // Accented letters English borrows (café, naïve, façade, über); any other accented Latin letter, or ¿ ¡, points elsewhere.
 static final String ENGLISH_ACCENTS="éèêëïîôûçàâäöü";

 /** The languages a text is written in: "zh", "en", another code, or "other" for a script without rules. */
 static Set<String> of(String s){
  Set<String> out=new TreeSet<>();if(s==null||s.isEmpty())return out;
  Map<String,Integer> count=new HashMap<>();int total=0;
  for(int i=0;i<s.length();){
   int cp=s.codePointAt(i);i+=Character.charCount(cp);
   if(!Character.isLetter(cp))continue;
   Character.UnicodeScript sc=Character.UnicodeScript.of(cp);
   String key;
   switch(sc){
    case HAN:key="han";break;
    case HIRAGANA:case KATAKANA:key="kana";break;
    case LATIN:key="latin";break;
    case COMMON:case INHERITED:continue;   // e.g. the prolonged sound mark, fullwidth forms counted elsewhere
    case HANGUL:key="ko";break;
    default:key=sc.name().toLowerCase(Locale.ROOT);
   }
   count.merge(key,1,Integer::sum);total++;
  }
  if(total==0)return out;
  // The main script has the most letters; a tie goes to a script with rules ("10μg" is Latin).
  Set<String> ruled=Set.of("han","kana","latin");String main=null;int top=0;
  for(Map.Entry<String,Integer> e:count.entrySet())if(e.getValue()>top||(e.getValue()==top&&ruled.contains(e.getKey())&&!ruled.contains(main))){top=e.getValue();main=e.getKey();}
  Set<String> scripts=new HashSet<>();
  for(Map.Entry<String,Integer> e:count.entrySet())if(e.getKey().equals(main)||(e.getValue()>=2&&e.getValue()*10>=total*3))scripts.add(e.getKey());
  if(scripts.contains("kana"))out.add("ja");else if(scripts.contains("han"))out.add("zh");
  for(String k:scripts)if(!Set.of("kana","han","latin").contains(k))out.add(k);
  if(scripts.contains("latin"))out.add(latin(s));
  return out;
 }
 /** English unless another Latin-script language has telltale words (see the class comment), or most words carry letters English does not use. */
 static String latin(String s){
  Map<String,Integer> votes=new HashMap<>(),weak=new HashMap<>();int english=0,words=0,foreignWords=0;boolean marks=s.indexOf('¿')>=0||s.indexOf('¡')>=0;
  Matcher m=LATIN_WORD.matcher(s);
  while(m.find()){String w=m.group().toLowerCase(Locale.ROOT).replace('’','\'');words++;if(ENGLISH.contains(w))english++;
   if(foreign(w))foreignWords++;
   for(Map.Entry<String,Set<String>> e:LATIN_WORDS.entrySet())if(e.getValue().contains(w))(SHARED.contains(w)?weak:votes).merge(e.getKey(),1,Integer::sum);}
  boolean accents=marks||foreignWords>0;
  String best=null;int top=0;for(Map.Entry<String,Integer> e:votes.entrySet())if(e.getValue()>top){top=e.getValue();best=e.getKey();}
  if(best!=null&&top>english&&(top>=2||accents||(english==0&&words>=3)))return best;
  // Shared words alone mark a language only together: two for it, in three or more words with no English word.
  if(english==0&&words>=3){String w2=null;int t2=1;for(Map.Entry<String,Integer> e:weak.entrySet()){int t=e.getValue()+votes.getOrDefault(e.getKey(),0);if(t>t2){t2=t;w2=e.getKey();}}if(w2!=null)return w2;}
  if((marks||foreignWords*2>words)&&english==0)return best!=null?best:"latin";
  return "en";
 }
 /** A word with a Latin letter English does not borrow. */
 static boolean foreign(String w){
  for(int i=0;i<w.length();){int cp=w.codePointAt(i);i+=Character.charCount(cp);
   if(cp>0x7F&&Character.isLetter(cp)&&Character.UnicodeScript.of(cp)==Character.UnicodeScript.LATIN&&cp<0xFF00&&ENGLISH_ACCENTS.indexOf(Character.toLowerCase(cp))<0)return true;}
  return false;
 }
 /**
  * Whether a conversation turn is too short to say anything: under eight characters, unless it holds three or more Chinese,
  * Japanese or Korean characters, which carry a word each ("我住在杭州" is five).
  */
 static boolean tooShort(String text){
  int dense=0;for(int i=0;i<text.length();){int cp=text.codePointAt(i);i+=Character.charCount(cp);Character.UnicodeScript sc=Character.UnicodeScript.of(cp);if(sc==Character.UnicodeScript.HAN||sc==Character.UnicodeScript.HIRAGANA||sc==Character.UnicodeScript.KATAKANA||sc==Character.UnicodeScript.HANGUL)dense++;}
  return dense<3&&text.codePointCount(0,text.length())<8;
 }
 /** Whether the privacy rules can read every language in the text. Text with no letters is covered. */
 static boolean covered(String s){return SUPPORTED.containsAll(of(s));}
}
