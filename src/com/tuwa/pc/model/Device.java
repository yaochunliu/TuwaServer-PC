package com.tuwa.pc.model;

/** 设备资料模型（对齐原版 Android model/Device）。 */
public class Device {
    public String sn = "";
    public int babyId = 0;
    public String babyName = "";
    public int rid = 0;
    public String productName = "";
    public long lastSeen = 0;
    public int gender = 1;      // 1=男 2=女
    public int year = 0;
    public int month = 0;
    public int grade = 0;       // 0=未设置 1-6=年级
    public String testingCovidUrl = "";
    public String accountHash = "";

    public String getGenderText() { return gender == 2 ? "女" : "男"; }

    public String getGradeText() {
        return grade <= 0 ? "未设置" : (grade <= 6 ? grade + "年级" : "年级" + grade);
    }

    public String getBirthText() {
        if (year <= 0 && month <= 0) return "未设置";
        StringBuilder sb = new StringBuilder();
        if (year > 0) sb.append(year).append("年");
        if (month > 0) sb.append(month).append("月");
        return sb.toString();
    }

    public String getDisplayName() {
        return (babyName == null || babyName.trim().isEmpty()) ? sn : babyName;
    }
}
