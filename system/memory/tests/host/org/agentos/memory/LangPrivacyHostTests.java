package org.agentos.memory;

/**
 * Host checks that privacy coverage fails closed (Lang.covered): a short phrase in a script without rules inside English
 * text is unreadable to the rules, so it is sensitive, while a name written in another script is not. Lang and the
 * privacy patterns use only java.util.regex and Character, so they run unchanged on a host JVM.
 */
public final class LangPrivacyHostTests {
 static int checks;
 static void check(boolean b,String what){checks++;if(!b)throw new AssertionError(what);}
 public static void main(String[] a){
  String hiv="Remember у меня ВИЧ, appointment tomorrow at the clinic downtown";
  check(Lang.of(hiv).equals(java.util.Set.of("en")),"of() stays lenient: a short Cyrillic phrase in English text reads as English for date and reminder rules");
  check(!Lang.covered(hiv)&&Privacy.selfSensitive(hiv)&&Privacy.thirdPartySensitive(hiv),"but the privacy rules cannot read it: covered() fails closed and the text is sensitive");
  check(!Lang.covered("Remember Мой Диагноз at the clinic tomorrow morning"),"adjacent capitalised words do not get a single name's exemption");
  check(Lang.covered("Call Владимир and invite Σοφία tomorrow about the contract"),"separate names in English text stay readable");
  check(!Lang.covered("Remember ВИЧ test on Friday"),"an all-capitals word in another script is a word, not a name");
  check(!Lang.covered("Note: मुझे कैंसर है, see the doctor on Friday"),"Devanagari words stay whole across their vowel signs");
  check(!Lang.covered("Call 김민수 tomorrow about the contract"),"a word in a script without capitals cannot be told from a name, so it stays unreadable");
  check(Lang.covered("Call Владимир tomorrow about the contract")&&!Privacy.selfSensitive("Call Владимир tomorrow about the contract"),"a capitalised name in another script is readable");
  check(Lang.covered("β版 ships Friday, take 10μg")&&Lang.covered("Lunch with Σοφία on Friday"),"single letters are symbols; a capitalised Greek name is a name");
  check(Lang.covered("明晚七点吃饭")&&Lang.covered("Dinner at 7 tomorrow?")&&Lang.covered("3305 6-1 ¥46.5"),"Chinese, English and letterless text stay covered");
  check(!Lang.covered("Завтра встреча")&&!Lang.covered("내일 회의 있어요"),"text in another script stays unreadable");
  System.out.println("LangPrivacyHostTests: "+checks+" checks passed");
 }
}
