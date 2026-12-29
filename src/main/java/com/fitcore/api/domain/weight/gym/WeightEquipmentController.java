package com.fitcore.api.domain.weight.gym;

import lombok.RequiredArgsConstructor;

import jakarta.validation.Valid;

import java.util.List;

import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

import com.fitcore.api.domain.weight.trainer.WeightMemberAlias;

/**
 * 본인 경로는 사용자 ID 를 받지 않는다. 회원 ID 나 그 회원과의 linkId 를 받는 것은 트레이너의 조회뿐이고 서비스가 요청마다 권한을
 * 확인한다.
 */
@RestController
@RequiredArgsConstructor
@RequestMapping("/api/weight")
public class WeightEquipmentController {
    private final WeightEquipmentService service;
    private final WeightMemberAlias alias;

    @GetMapping("/equipment")
    public List<WeightEquipment> list() {
        return service.list();
    }

    @PostMapping("/equipment")
    public WeightEquipment create(@Valid @RequestBody WeightEquipmentRequest request) {
        return service.create(request);
    }

    @PutMapping("/equipment/{id}")
    public WeightEquipment update(@PathVariable String id, @Valid @RequestBody WeightEquipmentRequest request) {
        return service.update(id, request);
    }

    @PostMapping("/equipment/{id}/select")
    public WeightEquipment select(@PathVariable String id) {
        return service.select(id);
    }

    @DeleteMapping("/equipment/{id}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void delete(@PathVariable String id) {
        service.delete(id);
    }

    @GetMapping("/members/{memberId}/equipment")
    public List<WeightEquipment> sharedBy(@PathVariable String memberId) {
        return service.sharedBy(alias.memberId(memberId));
    }
}
