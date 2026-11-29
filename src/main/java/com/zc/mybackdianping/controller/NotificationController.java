package com.zc.mybackdianping.controller;

import com.zc.mybackdianping.dto.NotificationReadDTO;
import com.zc.mybackdianping.dto.Result;
import com.zc.mybackdianping.service.INotificationService;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/notification")
@RequiredArgsConstructor
public class NotificationController {
    private final INotificationService notificationService;

    @GetMapping("/page")
    public Result page(
            @RequestParam("current") Integer current ,
            @RequestParam(value = "type", required = false) Integer type
    ){
        return  notificationService.getPages(current, type);
    }

    @GetMapping("/unread")
    public Result unread(){
        return notificationService.getUnreadCount();
    }

    @PutMapping("/read")
    public Result read(@RequestBody NotificationReadDTO notificationReadDTO){
        return notificationService.readNotification(notificationReadDTO);
    }
}
