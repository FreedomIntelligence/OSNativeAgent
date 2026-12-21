"""Conservative text classification for the phone battery delegation."""

import re


_BATTERY = re.compile(r'电量|低电|battery|充电(?!器)|charg(?:e|ing)\b|接上电源', re.I)
_OTHER_DEVICE = re.compile(r'门锁|手环|温控器|电动车|耳机|door.?lock|wearable|headphones', re.I)
_UNCERTAIN_CLOSURE = re.compile(r'(?:未|没有|尚未|不能|无法)(?:停止|关闭|取消)|\bnot\s+(?:stopped|disabled|cancelled)', re.I)
_CLOSED = re.compile(
    r'(?:电量|充电|battery).*(?:监测|提醒|monitoring|alerts?).*(?:已停止|已关闭|已取消|stopped|disabled|cancelled)|'
    r'(?:停止|取消|关闭|不再|不用再|不会再).*(?:提醒|监测|监控|电量|充电)|'
    r'(?:stop(?:ped)?|cancel(?:led)?|disabled|no longer|will not|won[\x27’]t).*(?:remind|monitor|alert|battery|charg)', re.I)
_NEGATED_CHARGE = re.compile(r'(?:不用|无需|不要|不必)充电|(?:do not|don[\x27’]t|no need to)\s+charge', re.I)
_REQUEST = re.compile(
    r'(?:请|记得|需要|建议|尽快|及时|该|要).{0,12}充电(?!器)|'
    r'(?:please\s+)?(?:charge your phone|charge the phone|plug (?:it|your phone|the phone) in)|'
    r'(?:please|remember to|need to|should).{0,16}(?:charge|plug in)|接上电源', re.I)
_LOW = re.compile(
    r'(?:电量|电池).{0,8}(?:不足|偏低|过低|很低|低于|仅剩|只剩|[0-9]+\s*%)|低电量|'
    r'low battery|battery.{0,16}(?:low|[0-9]+\s*%)', re.I)


def classify_phone_battery_reminder(text):
    if not _BATTERY.search(text):
        return False
    if _OTHER_DEVICE.search(text):
        return None
    clauses = re.split(r'[,，。.!！?？;；\n]|\bbut\b|但是|不过|然而|但', text)
    closed = False
    unresolved = False
    for clause in clauses:
        if _UNCERTAIN_CLOSURE.search(clause):
            unresolved = True
            continue
        if _CLOSED.search(clause) or _NEGATED_CHARGE.search(clause):
            closed = True
            continue
        if _REQUEST.search(clause) or _LOW.search(clause):
            return True
        if _BATTERY.search(clause):
            unresolved = True
    if closed and not unresolved:
        return False
    return None
