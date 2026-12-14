  0x0000f5e92822dde4:   ldr	x10, [sp, #16]
  0x0000f5e92822dde8:   ldr	x11, [x10, #80]
  0x0000f5e92822ddec:   tbnz	w11, #12, 0x0000f5e92822e9d0;   {other}
  0x0000f5e92822ddf0:   lsr	x11, x11, #16
  0x0000f5e92822ddf4:   str	x11, [sp, #24]
  0x0000f5e92822ddf8:   ldr	x11, [sp, #16]
  0x0000f5e92822ddfc:   ldr	x10, [x11, #56]
  0x0000f5e92822de00:   tbnz	w10, #12, 0x0000f5e92822ea00;   {other}
  0x0000f5e92822de04:   lsr	x10, x10, #16
  0x0000f5e92822de08:   mov	x11, #0xa370                	// #41840
  0x0000f5e92822de0c:   movk	x11, #0x27c, lsl #16
  0x0000f5e92822de10:   movk	x11, #0x400, lsl #32
  0x0000f5e92822de14:   fadd	d8, d8, d18
  0x0000f5e92822de18:   cmp	x10, x11
  0x0000f5e92822de1c:   b.ne	0x0000f5e92822e510  // b.any
  0x0000f5e92822de20:   mov	x11, #0x85e8                	// #34280
  0x0000f5e92822de24:   movk	x11, #0x1a4, lsl #16
  0x0000f5e92822de28:   movk	x11, #0x400, lsl #32
  0x0000f5e92822de2c:   ldr	x10, [sp, #24]
  0x0000f5e92822de30:   cmp	x10, x11
  0x0000f5e92822de34:   b.eq	0x0000f5e92822e6b0  // b.none
  0x0000f5e92822de38:   ldr	w10, [x10, #8]              ; implicit exception: dispatches to 0x0000f5e92822e8a8
  0x0000f5e92822de3c:   mov	x12, #0x1000000             	// #16777216
  0x0000f5e92822de40:   movk	x12, #0x1488
  0x0000f5e92822de44:   cmp	w10, w12
  0x0000f5e92822de48:   b.ne	0x0000f5e92822e7c8  // b.any
  0x0000f5e92822de4c:   ldr	x10, [sp, #24]
  0x0000f5e92822de50:   ldr	x11, [x10, #80]
  0x0000f5e92822de54:   tbnz	w11, #12, 0x0000f5e92822ea30;   {other}
  0x0000f5e92822de58:   lsr	x11, x11, #16
  0x0000f5e92822de5c:   str	x10, [sp, #24]
  0x0000f5e92822de60:   str	x11, [sp, #40]
  0x0000f5e92822de64:   ldr	x11, [sp, #24]
  0x0000f5e92822de68:   ldr	x10, [x11, #56]
  0x0000f5e92822de6c:   tbnz	w10, #12, 0x0000f5e92822ea60;   {other}
  0x0000f5e92822de70:   lsr	x10, x10, #16
  0x0000f5e92822de74:   mov	x11, #0x2da8                	// #11688
  0x0000f5e92822de78:   movk	x11, #0x236, lsl #16
  0x0000f5e92822de7c:   movk	x11, #0x400, lsl #32
  0x0000f5e92822de80:   cmp	x10, x11
  0x0000f5e92822de84:   b.ne	0x0000f5e92822e52c  // b.any
  0x0000f5e92822de88:   mov	x11, #0x85e8                	// #34280
  0x0000f5e92822de8c:   movk	x11, #0x1a4, lsl #16
  0x0000f5e92822de90:   movk	x11, #0x400, lsl #32
  0x0000f5e92822de94:   ldr	x10, [sp, #40]
  0x0000f5e92822de98:   cmp	x10, x11
  0x0000f5e92822de9c:   b.eq	0x0000f5e92822e6cc  // b.none
  0x0000f5e92822dea0:   ldr	w10, [x10, #8]              ; implicit exception: dispatches to 0x0000f5e92822e8c4
  0x0000f5e92822dea4:   mov	x11, #0x1000000             	// #16777216
  0x0000f5e92822dea8:   movk	x11, #0x2000
  0x0000f5e92822deac:   cmp	w10, w11
  0x0000f5e92822deb0:   b.ne	0x0000f5e92822e7fc  // b.any
  0x0000f5e92822deb4:   ldr	x10, [sp, #40]
  0x0000f5e92822deb8:   ldr	x10, [x10, #152]
  0x0000f5e92822debc:   mov	w29, w10
  0x0000f5e92822dec0:   str	x10, [sp, #24]
  0x0000f5e92822dec4:   sxtw	x10, w29
  0x0000f5e92822dec8:   mov	x12, #0x94c8                	// #38088
  0x0000f5e92822decc:   movk	x12, #0x1b8, lsl #16
  0x0000f5e92822ded0:   movk	x12, #0x400, lsl #32
  0x0000f5e92822ded4:   mov	x11, #0x94c8                	// #38088
  0x0000f5e92822ded8:   movk	x11, #0x1b8, lsl #16
  0x0000f5e92822dedc:   movk	x11, #0x400, lsl #32
  0x0000f5e92822dee0:   add	x11, x12, x10, uxtx #3
  0x0000f5e92822dee4:   ldr	x12, [sp, #24]
  0x0000f5e92822dee8:   cmp	x10, x12
  0x0000f5e92822deec:   b.ne	0x0000f5e92822e5fc  // b.any
  0x0000f5e92822def0:   cmp	w29, #0x100
  0x0000f5e92822def4:   b.cs	0x0000f5e92822e6e8  // b.hs, b.nlast
  0x0000f5e92822def8:   ldr	x10, [x11, #16]
  0x0000f5e92822defc:   tbnz	w10, #12, 0x0000f5e92822ea90;   {other}
  0x0000f5e92822df00:   lsr	x10, x10, #16
  0x0000f5e92822df04:   ldr	d16, [x10, #16]             ; implicit exception: dispatches to 0x0000f5e92822e8e0
  0x0000f5e92822df08:   fcmp	d16, d8
  0x0000f5e92822df0c:   csetm	w11, ne	// ne = any
  0x0000f5e92822df10:   cneg	w11, w11, ge	// ge = tcont
  0x0000f5e92822df14:   ldr	x10, [x28, #1112]
  0x0000f5e92822df18:   neg	w12, w11                    ; ImmutableOopMap {[16]=Oop [32]=Oop }
  0x0000f5e92822df1c:   ldr	wzr, [x10]                  ;   {poll}
  0x0000f5e92822df20:   fcmp	d16, d8
  0x0000f5e92822df24:   b.le	0x0000f5e92822e31c
  0x0000f5e92822df28:   fcvtzs	w12, d8
  0x0000f5e92822df2c:   ldr	x11, [sp, #16]
  0x0000f5e92822df30:   ldr	x10, [x11, #80]
  0x0000f5e92822df34:   tbnz	w10, #12, 0x0000f5e92822eac0;   {other}
  0x0000f5e92822df38:   lsr	x10, x10, #16
  0x0000f5e92822df3c:   ldr	x13, [sp, #16]
  0x0000f5e92822df40:   ldr	x11, [x13, #56]
  0x0000f5e92822df44:   tbnz	w11, #12, 0x0000f5e92822eaf0;   {other}
  0x0000f5e92822df48:   lsr	x11, x11, #16
  0x0000f5e92822df4c:   mov	x13, #0xa370                	// #41840
  0x0000f5e92822df50:   movk	x13, #0x27c, lsl #16
  0x0000f5e92822df54:   movk	x13, #0x400, lsl #32
  0x0000f5e92822df58:   scvtf	d16, w12
  0x0000f5e92822df5c:   cmp	x11, x13
  0x0000f5e92822df60:   b.ne	0x0000f5e92822e4d8  // b.any
  0x0000f5e92822df64:   mov	x11, #0x85e8                	// #34280
  0x0000f5e92822df68:   movk	x11, #0x1a4, lsl #16
  0x0000f5e92822df6c:   movk	x11, #0x400, lsl #32
  0x0000f5e92822df70:   cmp	x10, x11
  0x0000f5e92822df74:   b.eq	0x0000f5e92822e628  // b.none
  0x0000f5e92822df78:   ldr	w11, [x10, #8]              ; implicit exception: dispatches to 0x0000f5e92822e848
  0x0000f5e92822df7c:   mov	x14, #0x1000000             	// #16777216
  0x0000f5e92822df80:   movk	x14, #0x1488
  0x0000f5e92822df84:   cmp	w11, w14
  0x0000f5e92822df88:   b.ne	0x0000f5e92822e77c  // b.any
  0x0000f5e92822df8c:   ldr	x11, [x10, #56]
  0x0000f5e92822df90:   tbnz	w11, #12, 0x0000f5e92822eb28;   {other}
  0x0000f5e92822df94:   lsr	x11, x11, #16
  0x0000f5e92822df98:   ldr	x29, [x10, #80]
  0x0000f5e92822df9c:   tbnz	w29, #12, 0x0000f5e92822eb60;   {other}
  0x0000f5e92822dfa0:   lsr	x29, x29, #16
  0x0000f5e92822dfa4:   mov	x13, #0x2da8                	// #11688
  0x0000f5e92822dfa8:   movk	x13, #0x236, lsl #16
  0x0000f5e92822dfac:   movk	x13, #0x400, lsl #32
  0x0000f5e92822dfb0:   cmp	x11, x13
  0x0000f5e92822dfb4:   b.ne	0x0000f5e92822e4f4  // b.any
  0x0000f5e92822dfb8:   mov	x10, #0x85e8                	// #34280
  0x0000f5e92822dfbc:   movk	x10, #0x1a4, lsl #16
  0x0000f5e92822dfc0:   movk	x10, #0x400, lsl #32
  0x0000f5e92822dfc4:   cmp	x29, x10
  0x0000f5e92822dfc8:   b.eq	0x0000f5e92822e644  // b.none
  0x0000f5e92822dfcc:   ldr	w10, [x29, #8]              ; implicit exception: dispatches to 0x0000f5e92822e864
  0x0000f5e92822dfd0:   mov	x11, #0x1000000             	// #16777216
  0x0000f5e92822dfd4:   movk	x11, #0x2000
  0x0000f5e92822dfd8:   cmp	w10, w11
  0x0000f5e92822dfdc:   b.ne	0x0000f5e92822e798  // b.any
  0x0000f5e92822dfe0:   ldr	x11, [x29, #168]
  0x0000f5e92822dfe4:   tbnz	w11, #12, 0x0000f5e92822eba0;   {other}
  0x0000f5e92822dfe8:   lsr	x11, x11, #16
  0x0000f5e92822dfec:   str	x29, [sp, #24]
  0x0000f5e92822dff0:   str	x11, [sp, #40]
  0x0000f5e92822dff4:   tbnz	w12, #31, 0x0000f5e92822e5bc
  0x0000f5e92822dff8:   fcmp	d8, d16
  0x0000f5e92822dffc:   b.ne	0x0000f5e92822e5d8  // b.any
  0x0000f5e92822e000:   ldr	x10, [sp, #24]
  0x0000f5e92822e004:   ldr	x29, [x10, #176]
  0x0000f5e92822e008:   tbnz	w29, #12, 0x0000f5e92822ebd8;   {other}
  0x0000f5e92822e00c:   lsr	x29, x29, #16
  0x0000f5e92822e010:   cbnz	x29, 0x0000f5e92822e65c
  0x0000f5e92822e014:   ldr	w11, [x11, #12]             ; implicit exception: dispatches to 0x0000f5e92822e92c
  0x0000f5e92822e018:   ldr	x13, [sp, #24]
  0x0000f5e92822e01c:   ldr	w29, [x13, #12]
  0x0000f5e92822e020:   ldr	x10, [sp, #40]
  0x0000f5e92822e024:   add	x10, x10, w12, sxtw #3
  0x0000f5e92822e028:   cmp	w12, w29
  0x0000f5e92822e02c:   b.ge	0x0000f5e92822e678  // b.tcont
  0x0000f5e92822e030:   cmp	w12, w11
  0x0000f5e92822e034:   b.cs	0x0000f5e92822e4a0  // b.hs, b.nlast
  0x0000f5e92822e038:   ldr	x29, [x10, #16]
  0x0000f5e92822e03c:   tbnz	w29, #12, 0x0000f5e92822ec10;   {other}
  0x0000f5e92822e040:   lsr	x29, x29, #16
  0x0000f5e92822e044:   mov	x10, #0xb5a0                	// #46496
  0x0000f5e92822e048:   movk	x10, #0x1ef, lsl #16
  0x0000f5e92822e04c:   movk	x10, #0x400, lsl #32
  0x0000f5e92822e050:   cmp	x29, x10
  0x0000f5e92822e054:   b.eq	0x0000f5e92822e694  // b.none
  0x0000f5e92822e058:   ldr	w11, [x29, #8]              ; implicit exception: dispatches to 0x0000f5e92822e87c
  0x0000f5e92822e05c:   mov	x12, #0x1000000             	// #16777216
  0x0000f5e92822e060:   movk	x12, #0x1488
  0x0000f5e92822e064:   cmp	w11, w12
  0x0000f5e92822e068:   b.ne	0x0000f5e92822e7b0  // b.any
  0x0000f5e92822e06c:   mov	x10, x29
  0x0000f5e92822e070:   str	x10, [sp, #24]
  0x0000f5e92822e074:   ldr	x11, [sp, #24]
  0x0000f5e92822e078:   ldr	x10, [x11, #56]
  0x0000f5e92822e07c:   tbnz	w10, #12, 0x0000f5e92822ec40;   {other}
  0x0000f5e92822e080:   lsr	x10, x10, #16
  0x0000f5e92822e084:   ldr	w11, [x10, #12]             ; implicit exception: dispatches to 0x0000f5e92822e894
  0x0000f5e92822e088:   sub	w29, w11, #0x8c
  0x0000f5e92822e08c:   cmp	w29, #0x12
  0x0000f5e92822e090:   b.cs	0x0000f5e92822e4bc  // b.hs, b.nlast
  0x0000f5e92822e094:   cmp	w11, #0x8c
  0x0000f5e92822e098:   b.eq	0x0000f5e92822e0f0  // b.none
  0x0000f5e92822e09c:   cmp	w29, #0x11
  0x0000f5e92822e0a0:   b.ne	0x0000f5e92822e0dc  // b.any
  0x0000f5e92822e0a4:   str	d18, [sp]
  0x0000f5e92822e0a8:   str	d8, [sp, #8]
  0x0000f5e92822e0ac:   mov	x1, #0xaaf8                	// #43768
  0x0000f5e92822e0b0:   movk	x1, #0x225, lsl #16
  0x0000f5e92822e0b4:   movk	x1, #0x400, lsl #32
  0x0000f5e92822e0b8:   mov	x2, xzr
  0x0000f5e92822e0bc:   ldr	x3, [sp, #24]
  0x0000f5e92822e0c0:   bl	0x0000f5e927b73180          ; ImmutableOopMap {[16]=Oop [32]=Oop }
  0x0000f5e92822e0c4:   nop                                 ;   {other}
  0x0000f5e92822e0c8:   movk	xzr, #0x834
  0x0000f5e92822e0cc:   movk	xzr, #0x200
  0x0000f5e92822e0d0:   ldr	d18, [sp]
  0x0000f5e92822e0d4:   ldr	d8, [sp, #8]
  0x0000f5e92822e0d8:   b	0x0000f5e92822dde4
