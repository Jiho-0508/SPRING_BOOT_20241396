package com.example.demo.model.service;

import java.time.LocalDateTime;
import java.util.Collection;
import java.util.List;
import java.util.TreeSet; // [13주차 연습문제] 여러 모집글의 잠금 순서 통일

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.http.HttpStatus;
//import org.springframework.messaging.simp.SimpMessagingTemplate;

import com.example.demo.model.domain.Enrollment;
import com.example.demo.model.domain.Member;
import com.example.demo.model.domain.Post;
import com.example.demo.model.dto.SeatMessage;
import com.example.demo.model.dto.Notification;
import com.example.demo.model.repository.EnrollmentRepository;
import com.example.demo.model.repository.MemberRepository;
import com.example.demo.model.repository.PostRepository;

@Service // [11주차] 단계 4 : 신청 서비스
public class EnrollmentService {

    @Autowired
    private EnrollmentRepository enrollmentRepository;

    @Autowired
    private PostRepository postRepository;

    @Autowired
    private MemberRepository memberRepository;

    @Autowired // [12주차] 실시간 메시지
    private ApplicationEventPublisher eventPublisher; // [12주차] 단계 3 : 이벤트 발행 (보내기는 커밋 뒤에 RealtimeNotifier 가)

    // 내 신청 내역
    public List<Enrollment> findMine(String username) {
        return enrollmentRepository.findByMember_UsernameOrderByIdDesc(username);
    }

    // [11주차 연습문제 ①] 신청 취소
    @Transactional
    public void cancel(Long enrollmentId, String username) {

        // 신청 내역 조회
        Enrollment enrollment = enrollmentRepository.findById(enrollmentId)
                .orElseThrow(() -> new ResponseStatusException(
                        HttpStatus.NOT_FOUND,
                        "신청 내역을 찾을 수 없습니다."));

        // 본인의 신청인지 확인
        if (!enrollment.getMember().getUsername().equals(username)) {
            throw new AccessDeniedException("본인의 신청 내역만 취소할 수 있습니다.");
        }

        // 신청한 모집글 가져오기
        Post post = enrollment.getPost();

        // 신청한 회원 가져오기
        Member member = enrollment.getMember();

        // 신청 내역 삭제
        enrollmentRepository.delete(enrollment);

        // 모집글의 신청 인원 1명 감소
        // @Transactional에 의한 변경 감지로 자동 반영
        post.setAppliedCount(post.getAppliedCount() - 1);

        // [12주차 연습문제 ①] 남은 자리 실시간 알림 이벤트
        eventPublisher.publishEvent(SeatMessage.from(post));

        // [12주차 연습문제 ①] 모집글 작성자에게 신청 취소 알림
        String writer = post.getAuthor().getUsername();
        if (!writer.equals(username)) {
            eventPublisher.publishEvent(new Notification(writer,
                    member.getName() + "님이 '" + post.getTitle() + "' 신청을 취소했습니다.",
                    post.getId()));
        }
    }

    // 단계 4 : 바구니의 모집글을 한 번에 신청 확정
    @Transactional // 단계 5 : 하나라도 실패하면 모두 취소 (롤백)
    public int confirm(String username, Collection<Long> postIds) {

        if (postIds.isEmpty()) {
            throw new IllegalStateException("바구니가 비어 있습니다.");
        }

        Member member = memberRepository.findByUsername(username)
                .orElseThrow(() -> new IllegalStateException("회원이 존재하지 않습니다."));

        // [13주차 연습문제] 교착 상태 방지 : 모집글 번호를 오름차순으로 정렬한 뒤 같은 순서로 잠근다.
        TreeSet<Long> sortedPostIds = new TreeSet<>(postIds);

        for (Long postId : sortedPostIds) {

            Post post = postRepository.findByIdForUpdate(postId) // [13주차] 단계 3 : 잠그고 읽는다 (다른 신청은 줄 서서 기다린다)
                    .orElseThrow(() -> new IllegalStateException("삭제된 모집글이 바구니에 있습니다."));

            if (!post.isRecruit()) { // [13주차] 단계 1 : API 는 화면(담기 버튼)을 거치지 않는다 → 서버에서 다시 검사
                throw new IllegalStateException("모집글이 아닙니다 : " + post.getTitle());
            }

            if (enrollmentRepository.existsByMemberAndPost(member, post)) {
                throw new IllegalStateException("이미 신청한 모집글입니다 : " + post.getTitle());
            }

            if (post.isFull()) {
                throw new IllegalStateException("정원이 마감되었습니다 : " + post.getTitle());
            }

            Enrollment enrollment = new Enrollment();
            enrollment.setMember(member);
            enrollment.setPost(post);
            enrollment.setCreatedAt(LocalDateTime.now());

            try {
                enrollmentRepository.save(enrollment); // INSERT 신청 내역
            } catch (DataIntegrityViolationException e) { // [13주차] 단계 4 : UNIQUE 위반 = 같은 신청이 동시에 들어왔다
                throw new IllegalStateException("이미 신청한 모집글입니다 : " + post.getTitle());
            }

            post.setAppliedCount(post.getAppliedCount() + 1);
            postRepository.save(post); // UPDATE 신청 인원 + 1
            eventPublisher.publishEvent(SeatMessage.from(post)); // [12주차] 단계 3 : 이벤트만 던진다 (커밋되면 RealtimeNotifier 가 보낸다)

            String writer = post.getAuthor().getUsername();
            if (!writer.equals(username)) { // [12주차] 단계 4 : 모집글 쓴 사람에게 알림 (내 글에 내가 신청하면 생략)
                eventPublisher.publishEvent(new Notification(writer,
                        member.getName() + "님이 '" + post.getTitle() + "' 에 신청했습니다. ("
                                + post.getAppliedCount() + "/" + post.getCapacity() + ")",
                        post.getId()));
            }
        }

        return sortedPostIds.size();
    }
}