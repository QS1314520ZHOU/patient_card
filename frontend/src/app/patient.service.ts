import { Injectable } from '@angular/core';
import { HttpClient } from '@angular/common/http';
import { Observable } from 'rxjs';
import { environment } from '../environments/environment';

export interface RiskAssessment {
  level: 'low' | 'medium' | 'high' | 'unknown';
  result?: string;
  score?: string;
  assessTime?: string;
  assessName?: string;
}

export interface Patient {
  id: string;
  hisPid?: string;
  mrn?: string;
  name?: string;
  birthday?: string;
  /** 后端枚举 Male/Female，宿主数据也可能为 男/女、1/2、M/F，展示时统一映射。 */
  gender?: string;
  hisBed?: string;
  status?: string;
  dept?: string;
  deptCode?: string;
  medicalGroup?: string;
  admissionTime?: string;
  admissionDiagnosis?: string;
  admissionType?: string;
  icuAdmissionTime?: string;
  clinicalDiagnosis?: string;
  bedDoctor?: string;
  bedPhysician?: string;
  responsibleNurse?: string;
  nursingLevel?: string;
  illnessLevel?: string;
  allergic?: string;
  isolation?: string;
  diet?: string;
  newAdmission?: boolean;
  newAdmission24h?: boolean;
  hospitalAdmission?: boolean;
  surgeryAdmission?: boolean;
  transferIn?: boolean;
  hasSevereOrder?: boolean;
  hasCriticalOrder?: boolean;
  orderAlertKeywords?: string[];
  ventilator?: boolean;
  crrt?: boolean;
  difficultAirway?: boolean;
  ioInMl?: number;
  ioOutMl?: number;
  urineMl?: number;
  ioBalanceMl?: number;
  ioWindowStart?: string;
  ioWindowEnd?: string;
  vteRisk?: RiskAssessment;
  pipeRisk?: RiskAssessment;
  pressureDamageRisk?: RiskAssessment;
  nutritionRisk?: RiskAssessment;
  fallRisk?: RiskAssessment;
  bedNumber?: string;
  isEmpty?: boolean;
  age?: number;
  avatarSrc?: string;
}

export interface ConfigBed {
  id: string;
  hisName: string;
  showName: string;
  deptCode: string;
}

@Injectable({ providedIn: 'root' })
export class PatientService {
  private readonly apiUrl = environment.apiUrl + '/api/patients';

  constructor(private http: HttpClient) { }

  getConfigBedsByDeptCode(deptCode: string): Observable<ConfigBed[]> {
    return this.http.get<ConfigBed[]>(`${this.apiUrl}/config-beds/${encodeURIComponent(deptCode)}`);
  }

  getDashboardPatients(deptCode: string): Observable<Patient[]> {
    return this.http.get<Patient[]>(`${this.apiUrl}/dashboard/${encodeURIComponent(deptCode)}`);
  }
}
