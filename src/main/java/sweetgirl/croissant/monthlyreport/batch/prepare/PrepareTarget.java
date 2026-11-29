package sweetgirl.croissant.monthlyreport.batch.prepare;

/** 초안을 만들 회원 한 명. {@code retry} 는 어드민이 재시도로 되돌려 둔(PENDING) 초안이 이미 있다는 뜻이다. */
public record PrepareTarget(long memberId, boolean retry) {
}
